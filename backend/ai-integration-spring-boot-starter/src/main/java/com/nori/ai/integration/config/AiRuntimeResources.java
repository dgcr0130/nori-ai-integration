package com.nori.ai.integration.config;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.json.JsonMapper;

/** 전체 revision의 출처와 실제 자원 payload를 구별하여 준비 및 drain을 관측합니다. */
public final class AiRuntimeResources implements org.springframework.context.SmartLifecycle {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final AiIntegrationProperties properties;
    private volatile AiIntegrationProperties.Runtime metadata;
    private final AtomicBoolean draining = new AtomicBoolean();
    private volatile boolean databaseVerified;
    private final java.util.List<java.util.function.BooleanSupplier> occupants=new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.List<Runnable> stopAccepting=new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile boolean running=true;
    /** 처리기 등록이 없으면 업무 DB를 쓰지 않으므로 DB 예산 검증 없이 준비된다. */
    public AiRuntimeResources(AiIntegrationProperties properties, java.util.List<com.nori.ai.integration.api.AiToolRegistration> registrations) {
        this.properties = properties;
        validate(properties);
        metadata = properties.runtime();
        databaseVerified = properties.database()==null||registrations.isEmpty();
    }
    public AiIntegrationProperties properties() { return properties; }
    public boolean ready() { return transportReady(); }
    /** 이미 예약한 연결은 일시 제한 뒤에도 완료할 수 있으며 실제 종료 때만 송신을 닫습니다. */
    public boolean transportReady() { return databaseVerified && !draining.get(); }
    public boolean draining() { return draining.get(); }
    public void registerDrain(java.util.function.BooleanSupplier drained,Runnable stop) { occupants.add(drained);stopAccepting.add(stop); }
    public synchronized void beginDrain() { if(draining.compareAndSet(false,true))stopAccepting.forEach(Runnable::run); }
    public boolean drained(){return occupants.stream().allMatch(java.util.function.BooleanSupplier::getAsBoolean);}
    @Override public void start(){running=true;}
    @Override public boolean isRunning(){return running;}
    @Override public int getPhase(){return Integer.MAX_VALUE-100;}
    @Override public void stop(){beginDrain();if(drained())running=false;}
    @Override public void stop(Runnable callback){beginDrain();Thread.ofVirtual().name("nori-ai-drain").start(()->{try{while(!drained())Thread.sleep(50);running=false;callback.run();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}});}
    /** DB를 전혀 사용하지 않는 소비 앱이 실제 handler 경로를 확인한 뒤 명시합니다. TC는 실제 DataSource 검증을 사용합니다. */
    public void verifyDatabaseNotUsed(){databaseVerified=true;}
    public synchronized void verifyDatabase(int maximum, int minimumIdle) {
        if(properties.database()==null)throw new IllegalStateException("명시된 AI 업무 DB 예산이 없습니다.");
        databaseVerified = maximum == properties.database().maximumPoolSize()
                && minimumIdle == properties.database().minimumIdle();
        if (!databaseVerified) throw new IllegalStateException("AI 업무 DB의 실제 풀 예산이 파생 설정과 다릅니다.");
    }
    /** payload가 같을 때만 출처를 갱신하며 기존 client/handler를 재생성하지 않습니다. */
    public synchronized void reloadMetadata(AiIntegrationProperties.Runtime next) {
        validateMetadata(next);
        if (!next.relayPayloadSha256().equals(payloadHash(properties)))
            throw new IllegalArgumentException("AI 자원 payload 변경에는 실제 자원 적용과 drain이 필요합니다.");
        metadata = next;
    }
    /** ConfigMap 원자 교체 후 전체 파일을 다시 읽고 같은 자원 payload의 출처만 갱신합니다. */
    public synchronized void reloadMetadata(java.nio.file.Path source) throws java.io.IOException {
        if(java.nio.file.Files.size(source)>1024*1024)throw new IllegalArgumentException("AI 파생 설정 파일 상한 초과");
        var options=new org.yaml.snakeyaml.LoaderOptions();options.setAllowDuplicateKeys(false);options.setMaxAliasesForCollections(0);
        Object document=new org.yaml.snakeyaml.Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options)).load(java.nio.file.Files.readString(source));
        var root=map(document);var nori=map(root.get("nori"));var ai=map(nori.get("ai"));var integration=map(ai.get("integration"));
        var actual=new java.util.LinkedHashMap<String,Object>();for(String key:java.util.List.of("sse","rpc","tool","database","control"))if(integration.containsKey(key))actual.put(key,integration.get(key));
        if(!JSON.writeValueAsString(ordered(payload(properties))).equals(JSON.writeValueAsString(ordered(actual))))
            throw new IllegalArgumentException("AI 실제 자원 payload와 metadata 파일이 다릅니다.");
        reloadMetadata(JSON.convertValue(integration.get("runtime"),AiIntegrationProperties.Runtime.class));
    }
    private static Map<?,?> map(Object value){if(value instanceof Map<?,?> map)return map;throw new IllegalArgumentException("AI 파생 설정 객체 오류");}
    public Map<String,Object> applied() {
        var current=metadata;
        var result=new java.util.LinkedHashMap<String,Object>();
        if(current!=null){result.put("configRevision",current.configRevision());result.put("normalizedSha256",current.normalizedSha256());result.put("relayPayloadSha256",current.relayPayloadSha256());result.put("peakEvidenceSha256",current.peakEvidenceSha256());}
        result.put("ready",ready());result.put("draining",draining());result.put("databaseVerificationRequired",properties.database()!=null);result.put("databaseVerified",properties.database()!=null&&databaseVerified);result.put("payload",payload(properties));return java.util.Collections.unmodifiableMap(result);
    }
    public static Map<String,Object> payload(AiIntegrationProperties p) {
        var result=new java.util.LinkedHashMap<String,Object>(Map.of("sse", Map.of("maxConnections",p.sse().maxConnections(),"bufferBytesPerConnection",p.sse().bufferBytesPerConnection(),"lifetime",p.sse().lifetime().toString()),
                "rpc",Map.of("maxConnections",p.rpc().maxConnections(),"bufferBytesPerConnection",p.rpc().bufferBytesPerConnection()),
                "tool",Map.of("maxConcurrent",p.tool().maxConcurrent(),"maxQueued",p.tool().maxQueued(),"queueWaitLimit",p.tool().queueWaitLimit().toString(),"requestBytesPerConnection",p.tool().requestBytesPerConnection(),"responseBytesPerExecution",p.tool().responseBytesPerExecution()),
                "control",Map.of("protocolVersion",p.control().protocolVersion(),"queryProtocolVersion",p.control().queryProtocolVersion(),"reservedBytesPerConnection",p.control().reservedBytesPerConnection(),"maxConnections",p.control().maxConnections(),"bufferBytesPerConnection",p.control().bufferBytesPerConnection(),"metadataBytesPerCall",p.control().metadataBytesPerCall(),"requestTimeoutMillis",p.control().requestTimeoutMillis()),
                "database",p.database()==null?Map.of():Map.of("maximumPoolSize",p.database().maximumPoolSize(),"minimumIdle",p.database().minimumIdle())));
        if(p.database()==null)result.remove("database");return java.util.Collections.unmodifiableMap(result);
    }
    public static String payloadHash(AiIntegrationProperties p) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsString(ordered(payload(p))).getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static Object ordered(Object value) {
        if (value instanceof Map<?,?> map) { var sorted = new TreeMap<String,Object>(); map.forEach((k,v)->sorted.put(k.toString(),ordered(v))); return sorted; }
        return value;
    }
    public static void validate(AiIntegrationProperties p) {
        if (p.sse()==null || p.rpc()==null || p.tool()==null || p.control()==null) throw new IllegalStateException("AI 자원 설정이 필요합니다.");
        if(p.sse().maxConnections()<1 || p.rpc().maxConnections()<1 || p.sse().bufferBytesPerConnection()<1 || p.rpc().bufferBytesPerConnection()<1
                || p.sse().lifetime()==null || p.sse().lifetime().isNegative() || p.sse().lifetime().isZero() || p.sse().lifetime().toMillis()<1
                || p.tool().maxConcurrent()<1 || p.tool().maxQueued()<0 || p.tool().queueWaitLimit()==null
                || p.tool().queueWaitLimit().isZero() || p.tool().queueWaitLimit().isNegative()
                || p.database()!=null&&(p.database().maximumPoolSize()<1 || p.database().minimumIdle()<0 || p.database().minimumIdle()>p.database().maximumPoolSize()))
            throw new IllegalStateException("AI 파생 자원 예산이 유효하지 않습니다.");
        if(p.control().protocolVersion()!=1 || p.control().queryProtocolVersion()<1 || p.control().queryProtocolVersion()>2 || p.control().queryProtocolVersion()==1&&p.tool().maxQueued()!=0 || p.control().reservedBytesPerConnection()!=3*p.control().bufferBytesPerConnection()+16384 || p.control().maxConnections()!=1 || p.control().bufferBytesPerConnection()<512 || p.control().bufferBytesPerConnection()>65536 || p.control().metadataBytesPerCall()!=4096 || p.control().requestTimeoutMillis()!=Math.max(1,Math.min(2000,p.tool().queueWaitLimit().toMillis())) || p.tool().requestBytesPerConnection()!=65536 || p.tool().responseBytesPerExecution()!=1048576)throw new IllegalStateException("AI 업무 제어 protocol/유한 payload 예산이 다릅니다.");
        Math.addExact(p.tool().maxConcurrent(),p.tool().maxQueued());
        Math.multiplyExact((long)p.sse().maxConnections(),p.sse().bufferBytesPerConnection());
        p.sse().lifetime().toNanos(); p.tool().queueWaitLimit().toNanos();
        if(p.runtime()!=null){validateMetadata(p.runtime());if(!payloadHash(p).equals(p.runtime().relayPayloadSha256())) throw new IllegalStateException("AI 파생 자원 payload 지문이 다릅니다.");}
    }
    private static void validateMetadata(AiIntegrationProperties.Runtime m) {
        if(m==null || !digest(m.configRevision()) || !digest(m.normalizedSha256()) || !digest(m.relayPayloadSha256()) || !digest(m.peakEvidenceSha256())
                || !m.activationRequiresFreshRuntimeVerification()) throw new IllegalStateException("AI 파생 설정 출처가 유효하지 않습니다.");
    }
    private static boolean digest(String value) { return value!=null && value.matches("[0-9a-f]{64}"); }
}
