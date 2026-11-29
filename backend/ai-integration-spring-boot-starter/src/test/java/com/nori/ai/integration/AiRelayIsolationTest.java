package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import com.nori.ai.integration.config.AiIntegrationProperties.BrowserCredential;
import com.nori.ai.integration.observability.AiRequestLog;
import com.nori.ai.integration.web.AiGatewayRelay;
import com.nori.ai.integration.tool.AiToolDispatcher;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class AiRelayIsolationTest {
    @TempDir Path directory;
    @Test void actualOneHundredHttpSubscriptionsDoNotBorrowRpcOrToolCapacity() throws Exception {
        var release=new CountDownLatch(1);var executor=Executors.newVirtualThreadPerTaskExecutor();
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(executor);
        server.createContext("/",exchange->{try(exchange){
            if(exchange.getRequestURI().getPath().endsWith("/events")){exchange.getResponseHeaders().add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0);exchange.getResponseBody().write(": connected\n\n".getBytes(StandardCharsets.UTF_8));exchange.getResponseBody().flush();try{release.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}}
            else {byte[] body="{\"jobId\":\"rpc-result\"}".getBytes(StandardCharsets.UTF_8);exchange.getResponseHeaders().add("Content-Type","application/json");exchange.sendResponseHeaders(202,body.length);exchange.getResponseBody().write(body);}
        }});server.start();
        var p=AiResourceBudgetTest.budget(PhaseTwoFixtures.keys(directory,"http://127.0.0.1:"+server.getAddress().getPort(),BrowserCredential.HEADER,List.of("AI_READ")).properties(),100,5,2,100);
        var opened=new ArrayList<org.apache.hc.core5.http.ClassicHttpResponse>();var requests=new ArrayList<org.apache.hc.client5.http.classic.methods.HttpUriRequestBase>();
        try(var relay=new AiGatewayRelay(p);var tools=new AiToolDispatcher(Clock.systemUTC(),2,100,Duration.ofSeconds(10));var callers=Executors.newVirtualThreadPerTaskExecutor()){
            try {
                for(int i=0;i<100;i++){var browser=new MockHttpServletRequest("GET","/events");var request=relay.prepare(browser,"/v1/analyses/"+i+"/events",new byte[0],"fixture");requests.add(request);opened.add(relay.openSse(request));}
                assertThat(relay.applied()).containsEntry("sseLeased",100).containsEntry("rpcLeased",0).containsEntry("rpcQueueCapacity",0);
                var rpc=new MockHttpServletRequest("GET","/result");var response=new MockHttpServletResponse();relay.ordinary(relay.prepare(rpc,"/v1/analyses/rpc",new byte[0],"fixture"),response,new AiRequestLog(p));assertThat(response.getStatus()).isEqualTo(202);assertThat(response.getContentAsString()).contains("rpc-result");
                var results=new ArrayList<java.util.concurrent.Future<AiToolDispatcher.Completed>>();for(int i=0;i<100;i++)results.add(callers.submit(()->tools.execute(call->AiToolResultBoundaryTest.success(),Instant.now().plusSeconds(10),now->null)));for(var result:results)assertThat(result.get(10,TimeUnit.SECONDS).result()).isNotNull();
                relay.resources().beginDrain();assertThat(relay.drained()).isFalse();assertThat(relay.applied()).containsEntry("sseLeased",100);
            } finally {release.countDown();for(var response:opened)response.close();requests.forEach(org.apache.hc.client5.http.classic.methods.HttpUriRequestBase::cancel);await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(relay.drained()).isTrue());}
        }finally{release.countDown();server.stop(0);executor.shutdownNow();assertThat(executor.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
    }
}
