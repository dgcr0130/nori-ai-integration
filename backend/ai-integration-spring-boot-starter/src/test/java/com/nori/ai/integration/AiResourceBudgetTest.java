package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;
import com.nori.ai.integration.config.AiIntegrationProperties;
import com.nori.ai.integration.config.AiRuntimeResources;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AiResourceBudgetTest {
    static AiIntegrationProperties budget(AiIntegrationProperties p,int sse,int rpc,int concurrent,int queued) {
        var s=new AiIntegrationProperties.Sse(sse,65536,Duration.ofSeconds(180));
        var r=new AiIntegrationProperties.Rpc(rpc,65536);
        var t=new AiIntegrationProperties.ToolBudget(concurrent,queued,Duration.ofSeconds(60));
        var d=new AiIntegrationProperties.Database(4,0);
        var m=new AiIntegrationProperties.Runtime("a".repeat(64),"a".repeat(64),"a".repeat(64),"b".repeat(64),true);
        var draft=new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),p.gatewayBaseUrl(),p.serviceTokenFile(),p.actorPrivateJwkFile(),p.gatewayTokenFile(),p.delegationKeyFile(),p.permissionCodes(),p.reviewPermission(),p.tools(),s,r,t,d,m);
        m=new AiIntegrationProperties.Runtime(m.configRevision(),m.normalizedSha256(),AiRuntimeResources.payloadHash(draft),m.peakEvidenceSha256(),true);
        return new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),p.gatewayBaseUrl(),p.serviceTokenFile(),p.actorPrivateJwkFile(),p.gatewayTokenFile(),p.delegationKeyFile(),p.permissionCodes(),p.reviewPermission(),p.tools(),s,r,t,d,m);
    }
    static AiIntegrationProperties defaults(){return budget(new AiIntegrationProperties(true,AiIntegrationProperties.BrowserCredential.COOKIE,"Example_1","issuer","http://127.0.0.1:1",null,null,null,null,List.of("AI_READ"),"AI_READ",List.of()),35,25,2,98);}
    static Map<String,Object> settings(AiIntegrationProperties p) {
        var out=new LinkedHashMap<String,Object>();
        flatten("nori.ai.integration",AiRuntimeResources.payload(p),out);
        var m=p.runtime();flatten("nori.ai.integration.runtime",Map.of("configRevision",m.configRevision(),"normalizedSha256",m.normalizedSha256(),"relayPayloadSha256",m.relayPayloadSha256(),"peakEvidenceSha256",m.peakEvidenceSha256(),"activationRequiresFreshRuntimeVerification",true),out);
        return out;
    }
    private static void flatten(String prefix,Map<?,?> values,Map<String,Object> out){values.forEach((k,v)->{if(v instanceof Map<?,?> map)flatten(prefix+"."+k,map,out);else out.put((prefix+"."+k).replaceAll("([a-z])([A-Z])","$1-$2").toLowerCase(java.util.Locale.ROOT),v);});}
    @Test void payloadProvenanceAndStartupFailClosed(){
        var p=defaults();var resources=new AiRuntimeResources(p);
        assertThat(resources.ready()).isTrue();
        String payload=p.runtime().relayPayloadSha256();
        resources.reloadMetadata(new AiIntegrationProperties.Runtime("c".repeat(64),"c".repeat(64),payload,"b".repeat(64),true));
        assertThat(resources.applied()).containsEntry("configRevision","c".repeat(64)).containsEntry("relayPayloadSha256",payload);
        assertThatThrownBy(()->resources.reloadMetadata(new AiIntegrationProperties.Runtime("d".repeat(64),"d".repeat(64),"d".repeat(64),"b".repeat(64),true))).isInstanceOf(IllegalArgumentException.class);
        resources.beginDrain();assertThat(resources.ready()).isFalse();
        var invalid=new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),p.gatewayBaseUrl(),p.serviceTokenFile(),p.actorPrivateJwkFile(),p.gatewayTokenFile(),p.delegationKeyFile(),p.permissionCodes(),p.reviewPermission(),p.tools(),p.sse(),p.rpc(),new AiIntegrationProperties.ToolBudget(0,0,Duration.ofSeconds(60)),p.database(),p.runtime());
        assertThatThrownBy(()->new AiRuntimeResources(invalid)).isInstanceOf(IllegalStateException.class).hasMessage("AI 파생 자원 예산이 유효하지 않습니다.");
    }
    @Test void generatedYamlBindingAndMetadataFileReloadUseTheActualPayload(@org.junit.jupiter.api.io.TempDir java.nio.file.Path directory) throws Exception {
        var p=budget(PhaseTwoFixtures.keys(directory,"http://127.0.0.1:1",AiIntegrationProperties.BrowserCredential.HEADER,List.of("AI_READ")).properties(),100,25,2,98);
        var integration=new LinkedHashMap<String,Object>(AiRuntimeResources.payload(p));
        var metadata=Map.<String,Object>of("configRevision",p.runtime().configRevision(),"normalizedSha256",p.runtime().normalizedSha256(),"relayPayloadSha256",p.runtime().relayPayloadSha256(),"peakEvidenceSha256",p.runtime().peakEvidenceSha256(),"activationRequiresFreshRuntimeVerification",true);
        integration.put("runtime",metadata);
        var file=directory.resolve("relay.yaml");
        var json=tools.jackson.databind.json.JsonMapper.builder().build();
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of("nori",Map.of("ai",Map.of("integration",integration)))));
        var resources=new AiRuntimeResources(p);resources.reloadMetadata(file);
        var sources=new org.springframework.boot.env.YamlPropertySourceLoader().load("generated-relay",new org.springframework.core.io.FileSystemResource(file));
        var inputs=new LinkedHashMap<String,Object>();String prefix="nori.ai.integration.";
        inputs.put(prefix+"enabled",true);inputs.put(prefix+"browser-credential","HEADER");inputs.put(prefix+"system-id",p.systemId());inputs.put(prefix+"issuer",p.issuer());inputs.put(prefix+"gateway-base-url",p.gatewayBaseUrl());
        inputs.put(prefix+"service-token-file",p.serviceTokenFile().toString());inputs.put(prefix+"actor-private-jwk-file",p.actorPrivateJwkFile().toString());inputs.put(prefix+"delegation-key-file",p.delegationKeyFile().toString());inputs.put(prefix+"permission-codes[0]","AI_READ");inputs.put(prefix+"review-permission","AI_READ");
        new org.springframework.boot.test.context.runner.ApplicationContextRunner().withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(com.nori.ai.integration.config.AiIntegrationAutoConfiguration.class))
            .withBean(com.nori.ai.integration.api.AiRequestIdentityResolver.class,()->request->PhaseTwoFixtures.LOGGED_IN)
            .withInitializer(context->{context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("identity",inputs));sources.forEach(context.getEnvironment().getPropertySources()::addFirst);})
            .run(context->{assertThat(context).hasNotFailed();assertThat(context.getBean(AiIntegrationProperties.class).sse().maxConnections()).isEqualTo(100);});
        integration.put("rpc",Map.of("maxConnections",26,"bufferBytesPerConnection",65536));java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of("nori",Map.of("ai",Map.of("integration",integration)))));
        assertThatThrownBy(()->resources.reloadMetadata(file)).isInstanceOf(IllegalArgumentException.class);assertThat(resources.applied().get("relayPayloadSha256")).isEqualTo(p.runtime().relayPayloadSha256());
    }
    @Test void appliedMetadataIsOneImmutableSnapshotDuringReload() throws Exception {
        var p=defaults();var resources=new AiRuntimeResources(p);
        try(var readers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()){
            var writer=readers.submit(()->{for(int i=0;i<10000;i++){String revision=(i%2==0?"c":"d").repeat(64);resources.reloadMetadata(new AiIntegrationProperties.Runtime(revision,revision,p.runtime().relayPayloadSha256(),"b".repeat(64),true));}});
            for(int i=0;i<10000;i++){var applied=resources.applied();assertThat(applied.get("configRevision")).isEqualTo(applied.get("normalizedSha256"));}writer.get();
        }
    }
    @Test void actualDatabaseMustMatchAndTerminatingPodsKeepTheirAllocation(){
        var p=defaults();var tool=new AiIntegrationProperties.Tool("read",List.of("AI_READ"));
        p=new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),p.gatewayBaseUrl(),p.serviceTokenFile(),p.actorPrivateJwkFile(),p.gatewayTokenFile(),p.delegationKeyFile(),p.permissionCodes(),p.reviewPermission(),List.of(tool),p.sse(),p.rpc(),p.tool(),p.database(),p.runtime());
        var resources=new AiRuntimeResources(p);assertThat(resources.ready()).isFalse();
        assertThatThrownBy(()->resources.verifyDatabase(5,0)).isInstanceOf(IllegalStateException.class);
        resources.verifyDatabase(4,0);assertThat(resources.ready()).isTrue();resources.beginDrain();assertThat(resources.applied().get("payload")).isEqualTo(AiRuntimeResources.payload(p));
        int peak=7;assertThat(peak*p.database().maximumPoolSize()).isEqualTo(28);assertThat(peak*p.tool().maxConcurrent()).isEqualTo(14);
    }
    @Test void positiveNanosecondWaitAndLongWaitKeepPreciseDeadlineAndFiniteControlTimeout(){
        var p=defaults();
        for(var wait:List.of(Duration.ofNanos(1),Duration.ofDays(100))){
            var tool=new AiIntegrationProperties.ToolBudget(1,1,wait);
            var draft=new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),p.gatewayBaseUrl(),p.serviceTokenFile(),p.actorPrivateJwkFile(),p.gatewayTokenFile(),p.delegationKeyFile(),p.permissionCodes(),p.reviewPermission(),p.tools(),p.sse(),p.rpc(),tool,p.database(),p.runtime());
            var metadata=new AiIntegrationProperties.Runtime(p.runtime().configRevision(),p.runtime().normalizedSha256(),AiRuntimeResources.payloadHash(draft),p.runtime().peakEvidenceSha256(),true);
            var actual=new AiIntegrationProperties(draft.enabled(),draft.browserCredential(),draft.systemId(),draft.issuer(),draft.gatewayBaseUrl(),draft.serviceTokenFile(),draft.actorPrivateJwkFile(),draft.gatewayTokenFile(),draft.delegationKeyFile(),draft.permissionCodes(),draft.reviewPermission(),draft.tools(),draft.sse(),draft.rpc(),draft.tool(),draft.database(),metadata);
            var resources=new AiRuntimeResources(actual);assertThat(actual.tool().queueWaitLimit()).isEqualTo(wait);
            assertThat(actual.control().requestTimeoutMillis()).isEqualTo(wait.toMillis()<1?1:2000);
            assertThat(resources.applied().toString()).contains("queryProtocolVersion=2","maxConnections=1","reservedBytesPerConnection=212992");
        }
    }

}
