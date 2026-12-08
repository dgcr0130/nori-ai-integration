package com.nori.ai.integration.tool;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolHandler;
import com.nori.ai.integration.api.AiToolResult;
import com.nori.ai.integration.config.AiRuntimeResources;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** 대기는 DB/실행 슬롯을 쓰지 않으며 취소를 무시하는 처리기는 실제 반환까지 실행 슬롯을 점유합니다. */
public final class AiToolDispatcher implements AutoCloseable {
    private final ThreadPoolExecutor executor;
    private final Clock clock;
    private final Duration queueWait;
    private final AiRuntimeResources resources;
    private volatile boolean draining;
    private final java.util.concurrent.atomic.AtomicInteger handlers=new java.util.concurrent.atomic.AtomicInteger();
    public AiToolDispatcher(Clock clock, AiRuntimeResources resources) {
        this(clock,resources.properties().tool().maxConcurrent(),resources.properties().tool().maxQueued(),resources.properties().tool().queueWaitLimit(),resources);
    }
    public AiToolDispatcher(Clock clock,int concurrent,int queued,Duration queueWait) { this(clock,concurrent,queued,queueWait,null); }
    private AiToolDispatcher(Clock clock,int concurrent,int queued,Duration queueWait,AiRuntimeResources resources) {
        if(concurrent<1 || queued<0 || queueWait.isZero() || queueWait.isNegative()) throw new IllegalArgumentException("업무 실행·대기 예산 오류");
        this.clock=clock; this.queueWait=queueWait; this.resources=resources;
        BlockingQueue<Runnable> queue=queued==0?new SynchronousQueue<>():new ArrayBlockingQueue<>(queued);
        executor=new ThreadPoolExecutor(concurrent,concurrent,30,TimeUnit.SECONDS,queue,
                Thread.ofVirtual().name("nori-ai-tool-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
        executor.allowCoreThreadTimeOut(true);
        if(resources!=null)resources.registerDrain(this::drained,()->{draining=true;executor.shutdown();});
    }
    public interface StartControl {
        void beforeStart(Instant deadline);void assertLive();void onStop(Runnable listener);Failure failure();void executionFinished();
    }
    public record Completed(AiToolResult result,Instant observedAt) {}
    public Completed execute(AiToolHandler handler,Instant deadline,Function<Instant,AiToolCall> call){return execute(handler,deadline,call,null);}
    public Completed execute(AiToolHandler handler,Instant deadline,Function<Instant,AiToolCall> call,StartControl control) {
        if(draining || resources!=null && !resources.ready()) throw new Failure(503,"SOURCE_UNAVAILABLE","handler");
        if(!clock.instant().isBefore(deadline) || Thread.currentThread().isInterrupted()) throw timeout();
        Instant waitingUntil=clock.instant().plus(queueWait);
        if(deadline.isBefore(waitingUntil)) waitingUntil=deadline;
        final Instant waitEnd=waitingUntil;
        var started=new CompletableFuture<Instant>();
        final Future<Completed> future;
        try { future=executor.submit(()->{
            try{
            if(control!=null)try{control.beforeStart(waitEnd);}catch(Failure denied){throw new ControlDenied(denied);}
            Instant observed=clock.instant();
            if(!observed.isBefore(waitEnd) || Thread.currentThread().isInterrupted()) { started.completeExceptionally(new Expired()); throw new Expired(); }
            started.complete(observed);
            if(Thread.currentThread().isInterrupted() || !clock.instant().isBefore(deadline)) throw new Expired();
            if(control!=null)try{control.assertLive();}catch(Failure denied){throw new ControlDenied(denied);}
            handlers.incrementAndGet();
            try {
                AiToolCall input;
                try { input = call.apply(observed); }
                catch (Failure denied) { throw new ControlDenied(denied); }
                return new Completed(handler.handle(input), observed);
            }
            finally{handlers.decrementAndGet();}
            }catch(ControlDenied denied){started.completeExceptionally(denied);throw denied;}finally{if(control!=null)control.executionFinished();}
        }); } catch(RejectedExecutionException busy) { throw new Failure(429,"SOURCE_BUSY","handler"); }
        if(control!=null)control.onStop(()->{future.cancel(true);if(future instanceof Runnable runnable)executor.remove(runnable);started.completeExceptionally(control.failure());});
        try {
            started.get(nanos(waitEnd),TimeUnit.NANOSECONDS);
            Completed result=future.get(nanos(deadline),TimeUnit.NANOSECONDS);
            if(!clock.instant().isBefore(deadline)) throw timeout();
            return result;
        } catch(TimeoutException timeout) { throw timeout(); }
        catch(InterruptedException interrupted) { Thread.currentThread().interrupt(); throw timeout(); }
        catch(java.util.concurrent.CancellationException cancelled){throw control!=null&&control.failure()!=null?control.failure():timeout();}
        catch(ExecutionException failed) {
            if(failed.getCause() instanceof Expired) throw timeout();
            if(failed.getCause() instanceof ControlDenied denied)throw denied.reason;
            if(control!=null&&failed.getCause()==control.failure())throw control.failure();
            throw new Failure(503,"SOURCE_UNAVAILABLE","handler");
        } finally {
            future.cancel(true);
            // Future 취소는 실행 중 handler의 종료를 뜻하지 않으며 worker는 실제 finally 이후에만 비워집니다.
            if(future instanceof Runnable runnable) executor.remove(runnable);
        }
    }
    private long nanos(Instant end) { Duration remaining=Duration.between(clock.instant(),end); if(remaining.isZero()||remaining.isNegative())throw timeout(); return remaining.toNanos(); }
    private static Failure timeout(){return new Failure(504,"TIMEOUT","handler");}
    private static final class ControlDenied extends RuntimeException {private static final long serialVersionUID=1L;private final Failure reason;ControlDenied(Failure reason){this.reason=reason;}}
    private static final class Expired extends RuntimeException { private static final long serialVersionUID=1L; }
    public int activeHandlerCount(){return handlers.get();}
    public int activeCount(){return executor.getActiveCount();}
    public int queuedCount(){return executor.getQueue().size();}
    public boolean drained(){return activeCount()==0 && queuedCount()==0;}
    public synchronized void resize(int concurrent){if(concurrent<1)throw new IllegalArgumentException("업무 실행 정원 오류");if(concurrent<executor.getCorePoolSize()){executor.setCorePoolSize(concurrent);executor.setMaximumPoolSize(concurrent);}else{executor.setMaximumPoolSize(concurrent);executor.setCorePoolSize(concurrent);}}
    public void beginDrain(){draining=true; if(resources!=null)resources.beginDrain(); executor.shutdown();}
    @Override public void close(){
        draining=true;
        for(var waiting:executor.shutdownNow())if(waiting instanceof Future<?> future)future.cancel(true);
        try { if(!executor.awaitTermination(5,TimeUnit.SECONDS))throw new IllegalStateException("AI 업무 처리기가 아직 종료되지 않았습니다."); }
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException("AI 업무 종료가 중단되었습니다.",interrupted);}
    }
}
