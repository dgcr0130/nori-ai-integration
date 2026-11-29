package com.nori.ai.integration.tool;

import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.config.AiRuntimeResources;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Pod당 별도 연결 한 개로 유한 batch를 전달하며 idle polling과 호출별 제어 thread를 만들지 않습니다. */
public final class AiCallControl implements AutoCloseable {
    private final AiIntegrationProperties properties;
    private final AiRuntimeResources resources;
    private final Clock clock;
    private final ConcurrentHashMap<UUID,Handle> calls=new ConcurrentHashMap<>();
    private final Semaphore capacity,outputs;
    private final ScheduledThreadPoolExecutor scheduler=new ScheduledThreadPoolExecutor(1,Thread.ofVirtual().name("nori-ai-call-control-",0).factory());
    private final CloseableHttpClient client;
    private final ThreadPoolExecutor worker=new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(1),Thread.ofVirtual().name("nori-ai-control-http-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
    private final JsonMapper json=JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private ScheduledFuture<?> next;
    private volatile boolean polling;
    private boolean wakeRequested,closed;
    private final AtomicLong requests=new AtomicLong();
    public AiCallControl(AiIntegrationProperties properties,AiRuntimeResources resources,Clock clock){
        this.properties=properties;this.resources=resources;this.clock=clock;
        capacity=new Semaphore(Math.addExact(properties.tool().maxConcurrent(),properties.tool().maxQueued()));
        outputs=new Semaphore(properties.tool().maxConcurrent(),true);
        var manager=PoolingHttpClientConnectionManagerBuilder.create().setMaxConnTotal(1).setMaxConnPerRoute(1)
            .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(2)).setSocketTimeout(Timeout.ofSeconds(2)).build()).build();
        client=HttpClients.custom().setConnectionManager(manager).disableAutomaticRetries().disableRedirectHandling().disableCookieManagement().disableContentCompression()
            .setDefaultRequestConfig(RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(2)).setResponseTimeout(Timeout.ofSeconds(2)).build()).build();
        scheduler.setRemoveOnCancelPolicy(true);
        resources.registerDrain(()->calls.isEmpty()&&!polling,()->{});
    }
    public Handle register(String id,String ticket,String bodySha,String credential,Instant deadline){
        UUID call;
        try{call=UUID.fromString(id);if(!call.toString().equals(id))throw new IllegalArgumentException();}
        catch(RuntimeException invalid){throw new Failure(400,"INPUT_INVALID","delegate");}
        if(ticket==null||!ticket.matches("[A-Za-z0-9_-]{43}")||bodySha==null||!bodySha.matches("[0-9a-f]{64}"))throw new Failure(400,"INPUT_INVALID","delegate");
        synchronized(resources){synchronized(this){
            if(closed||!resources.ready())throw unavailable();
            if(!capacity.tryAcquire())throw new Failure(429,"SOURCE_BUSY","handler");
            var handle=new Handle(call,ticket,bodySha,credential,deadline);
            if(calls.putIfAbsent(call,handle)!=null){capacity.release();throw unavailable();}
            wake();return handle;
        }}
    }
    public final class Handle implements AiToolDispatcher.StartControl,AutoCloseable {
        private final UUID id,claim=UUID.randomUUID();
        private final String ticket,bodySha,credential;
        private final Instant deadline;
        private final CompletableFuture<Void> granted=new CompletableFuture<>();
        private final AtomicBoolean start=new AtomicBoolean(),returned=new AtomicBoolean();
        private final CopyOnWriteArrayList<Runnable> stops=new CopyOnWriteArrayList<>();
        private volatile Failure failure;
        private volatile boolean responseClosed,executionDone,entered,outputHeld;
        private volatile Instant grantEnd;
        Handle(UUID id,String ticket,String body,String credential,Instant deadline){this.id=id;this.ticket=ticket;bodySha=body;this.credential=credential;this.deadline=deadline;}
        @Override public void beforeStart(Instant end){
            synchronized(this){assertLive();entered=true;}
            try{
                if(!outputs.tryAcquire(remaining(end),TimeUnit.NANOSECONDS))throw timeout();
                outputHeld=true;assertLive();start.set(true);wake();
                granted.get(remaining(end),TimeUnit.NANOSECONDS);
                assertLive();
                if(grantEnd==null||!clock.instant().isBefore(grantEnd))throw timeout();
            }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw failure==null?timeout():failure;}
            catch(ExecutionException failed){throw failure==null?unavailable():failure;}
            catch(TimeoutException expired){stop(timeout());throw timeout();}
        }
        private long remaining(Instant limit){
            Instant end=deadline.isBefore(limit)?deadline:limit;
            Duration left=Duration.between(clock.instant(),end);
            if(left.isNegative()||left.isZero())throw timeout();return left.toNanos();
        }
        @Override public void assertLive(){if(failure!=null)throw failure;if(responseClosed||!clock.instant().isBefore(deadline))throw timeout();}
        @Override public void onStop(Runnable listener){stops.add(listener);if(failure!=null)listener.run();}
        @Override public Failure failure(){return failure;}
        @Override public void executionFinished(){executionDone=true;releaseIfDone();}
        private void stop(Failure reason){
            synchronized(this){if(failure!=null)return;failure=reason;granted.completeExceptionally(reason);}
            stops.forEach(Runnable::run);
        }
        private void decide(String state,Instant validUntil){
            if(failure!=null||responseClosed)return;
            if(!clock.instant().isBefore(deadline)){stop(timeout());return;}
            switch(state){
                case "STARTED"->{
                    if(!start.get())stop(unavailable());
                    else if(!granted.isDone()){
                        if(validUntil==null||validUntil.isAfter(deadline)||!clock.instant().isBefore(validUntil)){stop(timeout());return;}
                        grantEnd=validUntil;granted.complete(null);
                    }
                }
                case "WAITING"->{}
                case "TIMEOUT"->stop(timeout());
                default->stop(unavailable());
            }
        }
        @Override public void close(){
            synchronized(this){responseClosed=true;if(!entered)executionDone=true;}
            stop(timeout());releaseIfDone();
        }
        private void releaseIfDone(){
            if(responseClosed&&executionDone&&returned.compareAndSet(false,true)){
                calls.remove(id,this);if(outputHeld)outputs.release();capacity.release();stops.clear();
            }
        }
        @Override public String toString(){return "AiCallControlHandle[보호됨]";}
    }
    private synchronized void wake(){
        if(closed)return;wakeRequested=true;if(polling)return;
        if(next!=null)next.cancel(false);next=scheduler.schedule(this::dispatch,0,TimeUnit.NANOSECONDS);
    }
    private void dispatch(){
        synchronized(this){next=null;if(closed)return;polling=true;wakeRequested=false;}
        worker.execute(this::poll);
    }
    private void poll(){
        try{
            // 한 회차 안의 유한 snapshot 전체를 처리하므로 뒤쪽 대기 호출도 빠지지 않습니다.
            var snapshot=calls.values().stream().filter(h->!h.responseClosed&&h.failure==null)
                .sorted(Comparator.<Handle,Boolean>comparing(h->!h.start.get()||h.granted.isDone()).thenComparing(h->h.id)).toList();
            int max=Math.min(170,Math.max(1,(properties.control().bufferBytesPerConnection()-192)/320));
            var groups=new LinkedHashMap<String,List<Handle>>();
            for(var handle:snapshot){
                if(!clock.instant().isBefore(handle.deadline)){handle.stop(timeout());continue;}
                groups.computeIfAbsent(handle.credential,key->new ArrayList<>()).add(handle);
            }
            for(var group:groups.values())for(int offset=0;offset<group.size();offset+=max)exchange(group.subList(offset,Math.min(group.size(),offset+max)));
        }finally{
            synchronized(this){polling=false;if(!closed&&calls.values().stream().anyMatch(h->!h.responseClosed&&h.failure==null))next=scheduler.schedule(this::dispatch,wakeRequested?0:250,TimeUnit.MILLISECONDS);}
        }
    }
    private void exchange(List<Handle> batch){
        HttpPost request=null;
        try{
            for(String name:List.of("org.apache.hc.client5.http.wire","org.apache.hc.client5.http.headers"))if(org.slf4j.LoggerFactory.getLogger(name).isDebugEnabled())throw unavailable();
            String requestId=UUID.randomUUID().toString();var entries=new ArrayList<Map<String,Object>>();
            for(var h:batch)entries.add(Map.of("id",h.id.toString(),"ticket",h.ticket,"bodySha256",h.bodySha,"claim",h.claim.toString(),"start",h.start.get()&&!h.granted.isDone(),"deadline",h.deadline.toString()));
            byte[] body=json.writeValueAsBytes(Map.of("version","1","systemId",properties.systemId(),"requestId",requestId,"calls",entries));
            int bound=properties.control().bufferBytesPerConnection();if(body.length>bound)throw unavailable();
            request=new HttpPost(properties.gatewayBaseUrl()+"/internal/ai/v1/calls/control");
            request.setHeader("Authorization","Bearer "+batch.getFirst().credential);request.setEntity(new ByteArrayEntity(body,ContentType.APPLICATION_JSON));requests.incrementAndGet();
            HttpPost activeRequest=request;
            var guard=scheduler.schedule(activeRequest::cancel,properties.control().requestTimeoutMillis(),TimeUnit.MILLISECONDS);
            try(var response=client.executeOpen(null,request,null)){
                try{
                    String type=response.getFirstHeader("Content-Type")==null?"":response.getFirstHeader("Content-Type").getValue();
                    if(response.getCode()!=200||response.getEntity()==null||!type.split(";",2)[0].strip().equalsIgnoreCase("application/json"))throw unavailable();
                    byte[] bytes=response.getEntity().getContent().readNBytes(bound+1);if(bytes.length>bound)throw unavailable();
                    var result=json.readTree(bytes);
                    fields(result,Set.of("version","requestId","decisions"));
                    if(!string(result,"version").equals("1")||!string(result,"requestId").equals(requestId)||!result.get("decisions").isArray()||result.get("decisions").size()!=batch.size())throw unavailable();
                    var pending=new HashMap<UUID,Handle>();batch.forEach(h->pending.put(h.id,h));
                    var decisions=new LinkedHashMap<Handle,Map.Entry<String,Instant>>();
                    for(var value:result.get("decisions")){
                        fields(value,Set.of("id","state","validUntil"));
                        UUID id=UUID.fromString(string(value,"id"));var h=pending.remove(id);String state=string(value,"state");
                        if(h==null||!Set.of("STARTED","WAITING","TIMEOUT","SOURCE_UNAVAILABLE").contains(state))throw unavailable();
                        Instant end=value.get("validUntil").isNull()?null:Instant.parse(string(value,"validUntil"));
                        if(state.equals("STARTED")!=(end!=null))throw unavailable();
                        decisions.put(h,new AbstractMap.SimpleImmutableEntry<>(state,end));
                    }
                    if(!pending.isEmpty())throw unavailable();
                    // 전체 응답을 검증한 뒤에만 한 호출이라도 START를 열 수 있습니다.
                    decisions.forEach((handle,value)->handle.decide(value.getKey(),value.getValue()));
                }finally{request.cancel();}
            }finally{guard.cancel(false);}
        }catch(Exception unavailable){batch.forEach(h->h.stop(AiCallControl.unavailable()));}
        finally{if(request!=null)request.cancel();}
    }
    private static void fields(JsonNode node,Set<String> names){if(node==null||!node.isObject()||!Set.copyOf(node.propertyNames()).equals(names))throw unavailable();}
    private static String string(JsonNode node,String name){if(!node.get(name).isString())throw unavailable();return node.get(name).asString();}
    public int activeCalls(){return calls.size();}
    public int responseReservations(){return properties.tool().maxConcurrent()-outputs.availablePermits();}
    public int pendingTasks(){return scheduler.getQueue().size();}
    public long requestCount(){return requests.get();}
    private static Failure timeout(){return new Failure(504,"TIMEOUT","handler");}
    private static Failure unavailable(){return new Failure(503,"SOURCE_UNAVAILABLE","handler");}
    @Override public void close(){
        synchronized(this){if(!calls.isEmpty()||polling)throw new IllegalStateException("업무 제어의 실제 점유가 남아 있습니다");closed=true;if(next!=null)next.cancel(false);}
        scheduler.shutdownNow();worker.shutdown();
        try{client.close();if(!scheduler.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("업무 제어가 종료되지 않았습니다");}
        catch(java.io.IOException failure){throw new IllegalStateException(failure);}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}
    }
}
