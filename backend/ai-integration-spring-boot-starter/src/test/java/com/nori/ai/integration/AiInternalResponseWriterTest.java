package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import com.nori.ai.integration.config.*;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler.Response;
import com.nori.ai.integration.web.AiInternalResponseWriter;
import jakarta.servlet.*;
import java.io.*;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;

class AiInternalResponseWriterTest {
    static final Response TIMEOUT=new Response(504,"TIMEOUT","{\"errorCode\":\"TIMEOUT\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    static final class Output extends MockHttpServletResponse {
        final AtomicBoolean ready=new AtomicBoolean();final ByteArrayOutputStream bytes=new ByteArrayOutputStream();volatile WriteListener listener;boolean broken;
        @Override public ServletOutputStream getOutputStream(){return new ServletOutputStream(){
            @Override public boolean isReady(){return ready.get();}
            @Override public void setWriteListener(WriteListener value){if(broken)throw new IllegalStateException("fixture initialization");listener=value;}
            @Override public void write(int value){bytes.write(value);}
        };}
    }
    static MockHttpServletRequest request(){var request=new MockHttpServletRequest("POST","/internal/ai/v1/query");request.setAsyncSupported(true);return request;}
    @Test void unconsumedOutputKeepsConnectionAndDrainReservationAfterWorkFinished()throws Exception{
        var resources=new AiRuntimeResources(AiResourceBudgetTest.budget(AiResourceBudgetTest.defaults(),20,20,1,1),java.util.List.of());
        try(var writer=new AiInternalResponseWriter(resources,Clock.systemUTC())){
            var request=request();var response=new Output();var closed=new AtomicInteger();byte[] bytes="결과 원문".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            var reservation=writer.reserve(request);reservation.send(request,response,Instant.now().plusSeconds(10),()->new Response(200,null,bytes),TIMEOUT,closed::incrementAndGet);reservation.close();
            await().until(()->writer.activeTasks()==0&&response.listener!=null);assertThat(writer.activeConnections()).isOne();assertThat(resources.drained()).isFalse();assertThat(writer.pendingTimers()).isOne();
            var second=writer.reserve(request());assertThatThrownBy(()->writer.reserve(request())).isInstanceOfSatisfying(Failure.class,f->assertThat(f.code()).isEqualTo("SOURCE_BUSY"));second.close();
            resources.beginDrain();assertThatThrownBy(()->writer.reserve(request())).isInstanceOfSatisfying(Failure.class,f->assertThat(f.code()).isEqualTo("SOURCE_UNAVAILABLE"));
            response.ready.set(true);response.listener.onWritePossible();await().until(resources::drained);response.listener.onWritePossible();
            assertThat(response.bytes.toByteArray()).isEqualTo(bytes);assertThat(closed).hasValue(1);assertThat(writer.activeConnections()).isZero();
        }
    }
    @Test void timeoutClosesHttpButIgnoringWorkKeepsItsReservationUntilFinally()throws Exception{
        var resources=new AiRuntimeResources(AiResourceBudgetTest.defaults(),java.util.List.of());
        try(var writer=new AiInternalResponseWriter(resources,Clock.systemUTC())){
            var request=request();var response=new Output();response.ready.set(true);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var closed=new AtomicInteger();
            var reservation=writer.reserve(request);
            try{
                reservation.send(request,response,Instant.now().plusMillis(200),()->{entered.countDown();AiCallControlTest.ignoringInterrupt(release);return new Response(200,null,"late".getBytes(java.nio.charset.StandardCharsets.UTF_8));},TIMEOUT,closed::incrementAndGet);
                assertThat(entered.await(2,TimeUnit.SECONDS)).isTrue();await().until(()->closed.get()==1);
                assertThat(response.getStatus()).isEqualTo(504);assertThat(response.bytes.toByteArray()).isEqualTo(TIMEOUT.body());assertThat(writer.activeConnections()).isOne();assertThat(resources.drained()).isFalse();
                assertThatThrownBy(writer::close).isInstanceOf(IllegalStateException.class);
            }finally{release.countDown();reservation.close();}
            await().until(resources::drained);assertThat(closed).hasValue(1);
        }
    }
    @Test void unsupportedServletAndInitializationFailureNeverLeaveReservation(){
        var resources=new AiRuntimeResources(AiResourceBudgetTest.defaults(),java.util.List.of());
        try(var writer=new AiInternalResponseWriter(resources,Clock.systemUTC())){
            var unsupported=request();unsupported.setAsyncSupported(false);assertThatThrownBy(()->writer.reserve(unsupported)).isInstanceOf(Failure.class);assertThat(writer.activeConnections()).isZero();
            var request=request();var response=new Output();response.broken=true;var calls=new AtomicInteger();var closed=new AtomicInteger();
            var reservation=writer.reserve(request);reservation.send(request,response,Instant.now().plusSeconds(10),()->{calls.incrementAndGet();return new Response(200,null,new byte[0]);},TIMEOUT,closed::incrementAndGet);
            reservation.close();assertThat(calls).hasValue(0);assertThat(closed).hasValue(1);assertThat(writer.activeConnections()).isZero();assertThat(resources.drained()).isTrue();
        }
    }
}
