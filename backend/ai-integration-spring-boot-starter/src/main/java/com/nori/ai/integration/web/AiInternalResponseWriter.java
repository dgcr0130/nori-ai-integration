package com.nori.ai.integration.web;

import com.nori.ai.integration.config.AiRuntimeResources;
import com.nori.ai.integration.security.AiIdentityService.Failure;
import com.nori.ai.integration.tool.AiToolEnvelopeAssembler.Response;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.time.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** 내부 조회의 대기·출력을 Servlet thread와 분리하고 실제 응답 완료까지 연결 예약을 유지합니다. */
public final class AiInternalResponseWriter implements AutoCloseable {
    private final AiRuntimeResources resources;
    private final Clock clock;
    private final Semaphore capacity;
    private final int maximum;
    private final ThreadPoolExecutor tasks;
    private final ScheduledThreadPoolExecutor timers=new ScheduledThreadPoolExecutor(1,Thread.ofVirtual().name("nori-ai-query-timer-",0).factory());
    private final AtomicInteger active=new AtomicInteger();
    public AiInternalResponseWriter(AiRuntimeResources resources,Clock clock){
        this.resources=resources;this.clock=clock;
        maximum=Math.addExact(resources.properties().tool().maxConcurrent(),resources.properties().tool().maxQueued());
        capacity=new Semaphore(maximum);
        tasks=new ThreadPoolExecutor(0,maximum,30,TimeUnit.SECONDS,new SynchronousQueue<>(),Thread.ofVirtual().name("nori-ai-query-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
        timers.setRemoveOnCancelPolicy(true);
        resources.registerDrain(this::drained,()->{});
    }
    public Reservation reserve(HttpServletRequest request){
        synchronized(resources){
            if(!resources.ready()||!request.isAsyncSupported())throw unavailable();
            if(!capacity.tryAcquire())throw new Failure(429,"SOURCE_BUSY","handler");
            active.incrementAndGet();return new Reservation();
        }
    }
    public final class Reservation implements AutoCloseable {
        private final AtomicBoolean returned=new AtomicBoolean();
        private boolean handed;
        public void send(HttpServletRequest request,HttpServletResponse response,Instant deadline,Supplier<Response> work,Response timeoutResponse,Runnable onClose){
            synchronized(this){if(handed||returned.get())throw unavailable();handed=true;}
            AsyncContext async;
            try{async=request.startAsync(request,response);async.setTimeout(0);}
            catch(RuntimeException failure){onClose.run();release();throw unavailable();}
            new Exchange(async,response,deadline,work,timeoutResponse,onClose).start();
        }
        private void release(){if(returned.compareAndSet(false,true)){active.decrementAndGet();capacity.release();}}
        @Override public synchronized void close(){if(!handed)release();}
        private final class Exchange implements AsyncListener,WriteListener {
            private final AsyncContext async;
            private final HttpServletResponse response;
            private final Instant deadline;
            private final Supplier<Response> work;
            private final Response timeoutResponse;
            private final Runnable onClose;
            private final AtomicBoolean networkDone=new AtomicBoolean(),workDone=new AtomicBoolean(),closing=new AtomicBoolean();
            private ServletOutputStream output;
            private volatile Thread runner;
            private ScheduledFuture<?> timer;
            private byte[] body;
            private int cursor;
            Exchange(AsyncContext async,HttpServletResponse response,Instant deadline,Supplier<Response> work,Response timeoutResponse,Runnable onClose){this.async=async;this.response=response;this.deadline=deadline;this.work=work;this.timeoutResponse=timeoutResponse;this.onClose=onClose;}
            void start(){
                async.addListener(this);
                try{
                    output=response.getOutputStream();output.setWriteListener(this);
                    long nanos=Math.max(1,Duration.between(clock.instant(),deadline).toNanos());
                    timer=timers.schedule(this::expire,nanos,TimeUnit.NANOSECONDS);
                    tasks.execute(()->{
                        runner=Thread.currentThread();
                        try{
                            if(closing.get())return;
                            Response result=work.get();
                            synchronized(this){
                                if(closing.get())return;
                                byte[] payload=result.body();
                                if(payload.length>resources.properties().tool().responseBytesPerExecution())throw unavailable();
                                response.setStatus(result.http());response.setContentType("application/json");response.setCharacterEncoding("UTF-8");
                                body=payload;writeReady();
                            }
                        }catch(IOException|RuntimeException failure){terminate();}
                        finally{workDone.set(true);releaseIfDone();}
                    });
                    if(closing.get()&&runner!=null)runner.interrupt();
                }catch(IOException|RuntimeException failure){workDone.set(true);terminate();}
            }
            private synchronized void writeReady()throws IOException{
                while(!closing.get()&&body!=null&&cursor<body.length&&output.isReady()){
                    int length=Math.min(4096,body.length-cursor);output.write(body,cursor,length);cursor+=length;
                }
                if(!closing.get()&&body!=null&&cursor==body.length){body=null;closing.set(true);async.complete();}
            }
            private void expire(){
                Thread running=runner;if(running!=null)running.interrupt();
                synchronized(this){
                    if(closing.get())return;
                    if(!response.isCommitted()){
                        response.setStatus(timeoutResponse.http());response.setContentType("application/json");response.setCharacterEncoding("UTF-8");body=timeoutResponse.body();cursor=0;
                        try{writeReady();}catch(IOException disconnected){terminate();}
                    }
                }
                terminate();
            }
            private void terminate(){
                if(closing.compareAndSet(false,true)){
                    Thread running=runner;if(running!=null)running.interrupt();
                    try{async.complete();}catch(IllegalStateException ended){/* 완료 callback이 이미 응답 수명을 닫았습니다. */}
                }
            }
            private void releaseIfDone(){if(networkDone.get()&&workDone.get())release();}
            @Override public void onWritePossible()throws IOException{writeReady();}
            @Override public void onError(Throwable failure){terminate();}
            @Override public void onComplete(AsyncEvent event){
                if(networkDone.compareAndSet(false,true)){
                    closing.set(true);if(timer!=null)timer.cancel(false);onClose.run();
                    Thread running=runner;if(running!=null&&!workDone.get())running.interrupt();
                    synchronized(this){body=null;}releaseIfDone();
                }
            }
            @Override public void onTimeout(AsyncEvent event){expire();}
            @Override public void onError(AsyncEvent event){terminate();}
            @Override public void onStartAsync(AsyncEvent event){event.getAsyncContext().addListener(this);}
        }
    }
    public int activeConnections(){return active.get();}
    public int activeTasks(){return tasks.getActiveCount();}
    public int pendingTimers(){return timers.getQueue().size();}
    public boolean drained(){return active.get()==0&&tasks.getActiveCount()==0;}
    private static Failure unavailable(){return new Failure(503,"SOURCE_UNAVAILABLE","handler");}
    @Override public void close(){
        if(!drained())throw new IllegalStateException("내부 조회 HTTP의 실제 점유가 남아 있습니다");
        tasks.shutdown();timers.shutdownNow();
    }
}
