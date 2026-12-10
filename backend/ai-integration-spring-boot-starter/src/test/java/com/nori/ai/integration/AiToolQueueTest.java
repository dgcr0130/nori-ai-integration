package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import com.nori.ai.integration.config.AiRuntimeResources;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import com.nori.ai.integration.tool.AiToolDispatcher;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class AiToolQueueTest {
    private static void waitFor(CountDownLatch latch){try{latch.await();}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}}
    @Test void oneHundredSkewedRequestsUseBoundedExecutionAndAllComplete() throws Exception {
        try(var dispatcher=new AiToolDispatcher(Clock.systemUTC(),3,100,Duration.ofSeconds(10));var callers=Executors.newVirtualThreadPerTaskExecutor()) {
            var entered=new CountDownLatch(3);var release=new CountDownLatch(1);var active=new AtomicInteger();var maximum=new AtomicInteger();
            var results=new ArrayList<java.util.concurrent.Future<AiToolDispatcher.Completed>>();
            for(int i=0;i<100;i++)results.add(callers.submit(()->dispatcher.execute(call->{int current=active.incrementAndGet();maximum.accumulateAndGet(current,Math::max);entered.countDown();try{waitFor(release);return AiToolResultBoundaryTest.success();}finally{active.decrementAndGet();}},Instant.now().plusSeconds(15),now->null)));
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();await().atMost(Duration.ofSeconds(5)).untilAsserted(()->assertThat(dispatcher.queuedCount()).isEqualTo(97));
            assertThat(dispatcher.activeCount()).isEqualTo(3);release.countDown();for(var result:results)assertThat(result.get(10,TimeUnit.SECONDS).result()).isNotNull();
            assertThat(maximum.get()).isEqualTo(3);await().untilAsserted(()->assertThat(dispatcher.drained()).isTrue());
        }
    }
    @Test void queuedExpiryInterruptionAndSaturationNeverStartAbandonedHandlers() throws Exception {
        var release=new CountDownLatch(1);var entered=new CountDownLatch(1);var late=new AtomicInteger();
        try(var dispatcher=new AiToolDispatcher(Clock.systemUTC(),1,1,Duration.ofMillis(300));var callers=Executors.newVirtualThreadPerTaskExecutor()) {
            var running=callers.submit(()->dispatcher.execute(call->{entered.countDown();for(;;){try{release.await();break;}catch(InterruptedException ignored){/* 실제 종료 전 점유를 보존하는 대조 처리기입니다. */}}return AiToolResultBoundaryTest.success();},Instant.now().plusMillis(180),now->null));
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var waiting=callers.submit(()->dispatcher.execute(call->{late.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(5),now->null));
            await().untilAsserted(()->assertThat(dispatcher.queuedCount()).isEqualTo(1));
            assertThatThrownBy(()->dispatcher.execute(call->AiToolResultBoundaryTest.success(),Instant.now().plusSeconds(5),now->null)).isInstanceOfSatisfying(Failure.class,error->assertThat(error.code()).isEqualTo("SOURCE_BUSY"));
            assertThatThrownBy(()->running.get(3,TimeUnit.SECONDS)).hasCauseInstanceOf(Failure.class);
            assertThatThrownBy(()->waiting.get(3,TimeUnit.SECONDS)).hasCauseInstanceOf(Failure.class);
            assertThat(dispatcher.activeCount()).isEqualTo(1);assertThat(dispatcher.queuedCount()).isZero();assertThat(late.get()).isZero();
            var interrupted=new CountDownLatch(1);
            Thread thread=Thread.ofVirtual().start(()->{try{dispatcher.execute(call->{late.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(5),now->null);}catch(Failure error){assertThat(error.code()).isEqualTo("TIMEOUT");interrupted.countDown();}});
            await().untilAsserted(()->assertThat(dispatcher.queuedCount()).isEqualTo(1));thread.interrupt();assertThat(interrupted.await(3,TimeUnit.SECONDS)).isTrue();thread.join();
            assertThat(dispatcher.queuedCount()).isZero();dispatcher.resize(1);dispatcher.beginDrain();assertThat(dispatcher.drained()).isFalse();
            assertThatThrownBy(()->dispatcher.execute(call->AiToolResultBoundaryTest.success(),Instant.now().plusSeconds(5),now->null)).isInstanceOf(Failure.class);
            release.countDown();await().untilAsserted(()->assertThat(dispatcher.drained()).isTrue());assertThat(late.get()).isZero();
        } finally {release.countDown();}
    }
    @Test void startupAndExpiredInputsCannotRunHandler(){
        var p=AiResourceBudgetTest.defaults();var resources=new AiRuntimeResources(p,List.of());resources.beginDrain();var called=new AtomicInteger();
        try(var dispatcher=new AiToolDispatcher(Clock.systemUTC(),resources)){
            assertThatThrownBy(()->dispatcher.execute(call->{called.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(1),now->null)).isInstanceOf(Failure.class);
            assertThat(called.get()).isZero();
        }
        try(var dispatcher=new AiToolDispatcher(Clock.systemUTC(),1,1,Duration.ofSeconds(1))){assertThatThrownBy(()->dispatcher.execute(call->{called.incrementAndGet();return AiToolResultBoundaryTest.success();},Instant.now().minusSeconds(1),now->null)).isInstanceOf(Failure.class);assertThat(called.get()).isZero();}
    }
    @Test void shrinkingRetainsActualWorkersAndTerminatingInstanceAllocation() throws Exception {
        var release=new CountDownLatch(1);var entered=new CountDownLatch(6);var dispatchers=new ArrayList<AiToolDispatcher>();
        try(var callers=Executors.newVirtualThreadPerTaskExecutor()) {
            for(int pod=0;pod<3;pod++){var dispatcher=new AiToolDispatcher(Clock.systemUTC(),2,2,Duration.ofSeconds(10));dispatchers.add(dispatcher);for(int i=0;i<2;i++)callers.submit(()->dispatcher.execute(call->{entered.countDown();waitFor(release);return AiToolResultBoundaryTest.success();},Instant.now().plusSeconds(15),now->null));}
            assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();dispatchers.getFirst().beginDrain();dispatchers.get(1).resize(1);assertThat(dispatchers.stream().mapToInt(AiToolDispatcher::activeCount).sum()).isEqualTo(6);
            assertThat(dispatchers.getFirst().drained()).isFalse();assertThat(dispatchers.get(1).activeCount()).isEqualTo(2);release.countDown();await().untilAsserted(()->assertThat(dispatchers).allMatch(AiToolDispatcher::drained));
        }finally{release.countDown();dispatchers.forEach(AiToolDispatcher::close);}
    }
}
