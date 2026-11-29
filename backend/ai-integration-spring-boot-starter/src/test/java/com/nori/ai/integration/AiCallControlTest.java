package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import com.nori.ai.integration.config.*;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import com.nori.ai.integration.tool.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import tools.jackson.databind.json.JsonMapper;

class AiCallControlTest {
    static final JsonMapper JSON=JsonMapper.builder().build();
    static final class Gateway implements AutoCloseable {
        final HttpServer server;
        final ExecutorService threads=Executors.newFixedThreadPool(2);
        final Set<String> cancelled=ConcurrentHashMap.newKeySet();
        final Map<String,String> claims=new ConcurrentHashMap<>();
        final AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger(),requests=new AtomicInteger(),maxBytes=new AtomicInteger();
        volatile String fault="";
        final CountDownLatch replyRelease=new CountDownLatch(1);
        Gateway()throws Exception{
            server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(threads);
            server.createContext("/internal/ai/v1/calls/control",exchange->{
                int current=active.incrementAndGet();peak.accumulateAndGet(current,Math::max);requests.incrementAndGet();
                try{
                    if(fault.equals("disconnect")){exchange.close();return;}
                    byte[] bytes=exchange.getRequestBody().readNBytes(65537);maxBytes.accumulateAndGet(bytes.length,Math::max);var body=JSON.readTree(bytes);
                    var decisions=new ArrayList<Map<String,Object>>();
                    for(var call:body.path("calls")){
                        String id=call.path("id").asString(),claim=call.path("claim").asString();String state="WAITING";
                        if(cancelled.contains(id))state="TIMEOUT";
                        else if(call.path("start").asBoolean()){var previous=claims.putIfAbsent(id,claim);state=previous==null||previous.equals(claim)?"STARTED":"SOURCE_UNAVAILABLE";}
                        else if(claims.containsKey(id))state=claims.get(id).equals(claim)?"STARTED":"SOURCE_UNAVAILABLE";
                        var decision=new LinkedHashMap<String,Object>();decision.put("id",id);decision.put("state",state);
                        decision.put("validUntil",state.equals("STARTED")?Instant.now().plusSeconds(fault.equals("expired")?-1:1).toString():null);decisions.add(decision);
                    }
                    String requestId=fault.equals("nonce")?UUID.randomUUID().toString():body.path("requestId").asString();
                    byte[] response=JSON.writeValueAsBytes(Map.of("version",fault.equals("version")?"2":"1","requestId",requestId,"decisions",decisions));
                    if(fault.equals("oversize"))response=new byte[65537];
                    if(fault.equals("trickle")){
                        exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,0);
                        try(var output=exchange.getResponseBody()){output.write(123);output.flush();replyRelease.await();}
                        return;
                    }
                    exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(fault.equals("503")?503:200,response.length);
                    try(var output=exchange.getResponseBody()){output.write(response);}
                }catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                catch(java.io.IOException disconnected){/* client의 유한 종료를 관측한 대역입니다. */}
                finally{active.decrementAndGet();exchange.close();}
            });server.start();
        }
        String base(){return "http://127.0.0.1:"+server.getAddress().getPort();}
        @Override public void close(){replyRelease.countDown();server.stop(0);threads.shutdownNow();}
    }
    static final class Pod implements AutoCloseable {
        final AiRuntimeResources resources;
        final AiCallControl control;
        final AiToolDispatcher dispatcher;
        Pod(Gateway gateway,int concurrent,int queued){this(gateway,concurrent,queued,65536);}
        Pod(Gateway gateway,int concurrent,int queued,int buffer){
            var p=AiResourceBudgetTest.defaults();
            p=new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),gateway.base(),null,null,null,null,p.permissionCodes(),p.reviewPermission(),p.tools());
            p=AiResourceBudgetTest.budget(p,100,20,concurrent,queued);
            if(buffer!=65536){
                var control=new AiIntegrationProperties.Control(1,2,1,buffer,3*buffer+16384,4096,2000);
                var draft=new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),p.gatewayBaseUrl(),p.serviceTokenFile(),p.actorPrivateJwkFile(),p.gatewayTokenFile(),p.delegationKeyFile(),p.permissionCodes(),p.reviewPermission(),p.tools(),p.sse(),p.rpc(),p.tool(),p.database(),p.runtime(),control);
                var metadata=new AiIntegrationProperties.Runtime(p.runtime().configRevision(),p.runtime().normalizedSha256(),AiRuntimeResources.payloadHash(draft),p.runtime().peakEvidenceSha256(),true);
                p=new AiIntegrationProperties(p.enabled(),p.browserCredential(),p.systemId(),p.issuer(),p.gatewayBaseUrl(),p.serviceTokenFile(),p.actorPrivateJwkFile(),p.gatewayTokenFile(),p.delegationKeyFile(),p.permissionCodes(),p.reviewPermission(),p.tools(),p.sse(),p.rpc(),p.tool(),p.database(),metadata,control);
            }
            resources=new AiRuntimeResources(p);control=new AiCallControl(p,resources,Clock.systemUTC());dispatcher=new AiToolDispatcher(Clock.systemUTC(),resources);
        }
        AiCallControl.Handle handle(){return handle(UUID.randomUUID().toString());}
        AiCallControl.Handle handle(String id){return control.register(id,"t".repeat(43),"a".repeat(64),"fixture-credential",Instant.now().plusSeconds(15));}
        @Override public void close(){await().atMost(Duration.ofSeconds(5)).until(resources::drained);dispatcher.close();control.close();}
    }
    static void ignoringInterrupt(CountDownLatch release){boolean interrupted=false;while(release.getCount()>0)try{release.await();}catch(InterruptedException stop){interrupted=true;}if(interrupted)Thread.currentThread().interrupt();}
    @Test void remoteCancellationRemovesQueuedReservationOnAnotherPodWithoutStartingHandler()throws Exception{
        try(var gateway=new Gateway();var a=new Pod(gateway,1,2);var b=new Pod(gateway,1,2);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var release=new CountDownLatch(1);var entered=new CountDownLatch(1);var first=b.handle();String queuedId=UUID.randomUUID().toString();var queued=b.handle(queuedId);
            var running=callers.submit(()->{try{return b.dispatcher.execute(call->{entered.countDown();ignoringInterrupt(release);return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(10),at->null,first);}finally{first.close();}});
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();var count=new AtomicInteger();
            var waiting=callers.submit(()->{try{return b.dispatcher.execute(call->{count.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(10),at->null,queued);}finally{queued.close();}});
            await().until(()->b.dispatcher.queuedCount()==1);String id=gateway.claims.keySet().stream().findFirst().orElseThrow();
            assertThat(gateway.claims).hasSize(1);
            // G의 Job 취소 판정 대역은 조회 Pod와 관계없이 다음 control batch에 전달됩니다.
            gateway.cancelled.add(queuedId);
            assertThatThrownBy(()->waiting.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(Failure.class);
            assertThat(count).hasValue(0);assertThat(b.dispatcher.queuedCount()).isZero();
            assertThat(a.control.activeCalls()).isZero();assertThat(b.control.activeCalls()).isOne();assertThat(gateway.claims).containsKey(id);
            release.countDown();running.get(5,TimeUnit.SECONDS);
        }
    }
    @Test void cancellationIgnoringHandlerHoldsSlotAndOutputReservationUntilActualFinally()throws Exception{
        try(var gateway=new Gateway();var pod=new Pod(gateway,1,1);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var handle=pod.handle();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
            var result=callers.submit(()->{try{return pod.dispatcher.execute(call->{entered.countDown();ignoringInterrupt(release);return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(10),at->null,handle);}finally{handle.close();}});
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();gateway.cancelled.addAll(gateway.claims.keySet());
            try{assertThatThrownBy(()->result.get(5,TimeUnit.SECONDS)).hasCauseInstanceOf(Failure.class);assertThat(pod.dispatcher.activeCount()).isOne();assertThat(pod.control.responseReservations()).isOne();assertThat(pod.resources.drained()).isFalse();}
            finally{release.countDown();}
            await().until(pod.resources::drained);
        }
    }
    @Test void uncertainNonceProtocolExpiredGrantAndUnavailableResponsesFailClosed()throws Exception{
        for(String fault:List.of("nonce","version","expired","503","oversize"))try(var gateway=new Gateway();var pod=new Pod(gateway,1,1)){
            gateway.fault=fault;var calls=new AtomicInteger();var handle=pod.handle();
            try{assertThatThrownBy(()->pod.dispatcher.execute(call->{calls.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(5),at->null,handle)).isInstanceOf(Failure.class);assertThat(calls).hasValue(0);}
            finally{handle.close();}
        }
    }
    @Test void fiveTenAndHundredHandlersOverlapWithOneControlConnectionAndNoIdlePolling()throws Exception{
        for(int n:new int[]{5,10,100})try(var gateway=new Gateway();var pod=new Pod(gateway,n,n);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            Thread.sleep(300);assertThat(gateway.requests).hasValue(0);
            var entered=new CountDownLatch(n);var release=new CountDownLatch(1);var pending=new ArrayList<Future<?>>();long start=System.nanoTime();
            for(int i=0;i<n;i++){var handle=pod.handle();pending.add(callers.submit(()->{try{return pod.dispatcher.execute(call->{entered.countDown();ignoringInterrupt(release);return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(10),at->null,handle);}finally{handle.close();}}));}
            try{assertThat(entered.await(8,TimeUnit.SECONDS)).isTrue();assertThat(pod.dispatcher.activeCount()).isEqualTo(n);assertThat(gateway.peak).hasValue(1);assertThat(gateway.maxBytes.get()).isLessThanOrEqualTo(65536);System.out.println("P07_I_CONTROL n="+n+" overlapMs="+TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)+" controlRequests="+gateway.requests.get());}
            finally{release.countDown();}
            for(var value:pending)value.get(5,TimeUnit.SECONDS);
        }
    }
    @Test void disconnectedAndHeldControlResponseFailClosedBeforeServerCompletes()throws Exception{
        for(String fault:List.of("disconnect","trickle"))try(var gateway=new Gateway();var pod=new Pod(gateway,1,1)){
            gateway.fault=fault;var handle=pod.handle();var handlers=new AtomicInteger();
            try{
                assertThatThrownBy(()->pod.dispatcher.execute(call->{handlers.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(8),at->null,handle)).isInstanceOfSatisfying(Failure.class,f->assertThat(f.code()).isEqualTo("SOURCE_UNAVAILABLE"));
                assertThat(handlers).hasValue(0);assertThat(gateway.replyRelease.getCount()).isOne();
            }finally{handle.close();gateway.replyRelease.countDown();}
        }
    }
    @Test void oneHundredCallsWithSmallExecutionBudgetWaitAndAllReturnWithoutEarlyStart()throws Exception{
        try(var gateway=new Gateway();var pod=new Pod(gateway,2,98);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var count=new AtomicInteger();var pending=new ArrayList<Future<?>>();
            for(int i=0;i<100;i++){var handle=pod.handle();pending.add(callers.submit(()->{try{return pod.dispatcher.execute(call->{count.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(10),at->null,handle);}finally{handle.close();}}));}
            for(var result:pending)result.get(12,TimeUnit.SECONDS);assertThat(count).hasValue(100);assertThat(gateway.peak).hasValue(1);await().until(pod.resources::drained);
            System.out.println("P07_I_QUEUE completed=100 concurrent=2 queued=98 controlConnections="+gateway.peak.get()+" batches="+gateway.requests.get());
        }
    }

    @Test void minimumControlBufferChunksLargeMapInsteadOfRejectingTheBatch()throws Exception{
        try(var gateway=new Gateway();var pod=new Pod(gateway,2,8,512);var callers=Executors.newVirtualThreadPerTaskExecutor()){
            var count=new AtomicInteger();var pending=new ArrayList<Future<?>>();
            for(int i=0;i<10;i++){var handle=pod.handle();pending.add(callers.submit(()->{try{return pod.dispatcher.execute(call->{count.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(10),at->null,handle);}finally{handle.close();}}));}
            for(var result:pending)result.get(12,TimeUnit.SECONDS);assertThat(count).hasValue(10);assertThat(gateway.maxBytes.get()).isLessThanOrEqualTo(512);assertThat(gateway.requests.get()).isGreaterThanOrEqualTo(10);await().until(pod.resources::drained);
        }
    }

}
