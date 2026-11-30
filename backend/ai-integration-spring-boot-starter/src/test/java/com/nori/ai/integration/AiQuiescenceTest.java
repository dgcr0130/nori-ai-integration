package com.nori.ai.integration;

import static org.assertj.core.api.Assertions.*;

import com.nori.ai.integration.config.AiRuntimeResources;
import com.nori.ai.integration.tool.AiToolDispatcher;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** 일시 제한은 executor·기존 예약을 보존하며 옛 신호·종료 뒤 복원을 거절합니다. */
class AiQuiescenceTest {
    @Test void consecutiveOperationsUseGlobalActiveVersionsAndRejectOldOperationSignals() {
        var resources=new AiRuntimeResources(AiResourceBudgetTest.defaults());
        resources.quiesce(signal(resources,"A",31,true));resources.resume(signal(resources,"A",32,false));
        resources.quiesce(signal(resources,"B",35,true));
        assertThatThrownBy(()->resources.resume(signal(resources,"A",36,false))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->resources.quiesce(signal(resources,"A",31,true))).isInstanceOf(IllegalStateException.class);
        assertThat(resources.ready()).isFalse();
        resources.resume(signal(resources,"B",36,false));assertThat(resources.ready()).isTrue();
    }
    @Test void actualHandlerOccupancySurvivesPauseAndTheSameExecutorServesAfterExplicitResume() throws Exception {
        var resources = new AiRuntimeResources(AiResourceBudgetTest.defaults());
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        try (var dispatcher = new AiToolDispatcher(Clock.systemUTC(), resources);
             var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var running = callers.submit(() -> dispatcher.execute(call -> {
                entered.countDown();
                try { if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("시험 처리기 해제 실패"); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IllegalStateException(interrupted); }
                return null;
            }, Instant.now().plusSeconds(10), observed -> null));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var paused = signal(resources, "op", 1, true); resources.quiesce(paused);
            assertThat(resources.ready()).isFalse(); assertThat(resources.transportReady()).isTrue();
            assertThat(resources.drained()).isFalse(); assertThat(dispatcher.activeHandlerCount()).isEqualTo(1);
            assertThatThrownBy(() -> dispatcher.execute(call -> { throw new AssertionError("제한 뒤 신규 실행"); },
                    Instant.now().plusSeconds(1), observed -> null)).isInstanceOf(com.nori.ai.integration.security.AiIdentityService.Failure.class)
                    .extracting("code").isEqualTo("SOURCE_UNAVAILABLE");
            assertThatThrownBy(() -> resources.resume(signal(resources, "different", 2, false))).isInstanceOf(IllegalStateException.class);
            release.countDown(); running.get(5, TimeUnit.SECONDS);
            resources.resume(signal(resources, "op", 2, false));
            assertThat(resources.ready()).isTrue();
            assertThat(dispatcher.execute(call -> null, Instant.now().plusSeconds(1), observed -> null).result()).isNull();
            assertThatThrownBy(() -> resources.quiesce(paused)).isInstanceOf(IllegalStateException.class);
            resources.beginDrain();
            assertThatThrownBy(() -> resources.resume(signal(resources, "op", 3, false))).isInstanceOf(IllegalStateException.class);
        } finally { release.countDown(); }
    }
    private static AiRuntimeResources.Quiescence signal(AiRuntimeResources resources, String operation, long version, boolean active) {
        return new AiRuntimeResources.Quiescence(operation, "pod-1", version, resources.properties().runtime().relayPayloadSha256(), active);
    }
}
