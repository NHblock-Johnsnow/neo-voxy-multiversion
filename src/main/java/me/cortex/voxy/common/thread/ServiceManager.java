package me.cortex.voxy.common.thread;

import it.unimi.dsi.fastutil.HashCommon;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.Pair;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

public class ServiceManager {
    private static final class ThreadCtx {
        int shiftFactor = 0;
        long seed;//Random seed used for selecting service

        ThreadCtx() {
            this.seed = HashCommon.murmurHash3(System.nanoTime()^System.identityHashCode(this));
        }

        long rand(long size) {
            return ((this.seed = HashCommon.mix(this.seed)) >>> 1) % size;
        }
    }

    private final IntConsumer jobRelease;
    private final ThreadLocal<ThreadCtx> accelerationContext = ThreadLocal.withInitial(ThreadCtx::new);
    private final AtomicInteger totalJobs = new AtomicInteger();
    private volatile Service[] services = new Service[0];
    private volatile boolean isShutdown = false;

    public ServiceManager(IntConsumer jobRelease) {
        this.jobRelease = jobRelease;
    }


    public Service createServiceNoCleanup(Supplier<Runnable> ctxFactory, long weight) {
        return this.createService(()->new Pair<>(ctxFactory.get(), ()->{}), weight, "");
    }

    public Service createServiceNoCleanup(Supplier<Runnable> ctxFactory, long weight, String name) {
        return this.createService(()->new Pair<>(ctxFactory.get(), ()->{}), weight, name);
    }

    public Service createService(Supplier<Pair<Runnable, Runnable>> ctxFactory, long weight) {
        return this.createService(ctxFactory, weight, "");
    }

    public Service createService(Supplier<Pair<Runnable, Runnable>> ctxFactory, long weight, String name) {
        return this.createService(ctxFactory, weight, name, null);
    }
    public synchronized Service createService(Supplier<Pair<Runnable, Runnable>> ctxFactory, long weight, String name, BooleanSupplier limiter) {
        Service newService = new Service(ctxFactory, this, weight, name, limiter);
        var newServices = Arrays.copyOf(this.services, this.services.length+1);
        newServices[newServices.length-1] = newService;
        this.services = newServices;
        return newService;
    }

    public int tryRunAJob() {//Executes a single job on the current thread
        if (this.services.length == 0 || this.totalJobs.get() == 0) return 1;
        return this.runAJob0();
    }

    private int runAJob0() {//Executes a single job on the current thread
        var ctx = this.accelerationContext.get();
        outer:
        while (true) {
            boolean limited = false;
            var services = this.services;//Capture the current services array
            if (services.length == 0) return 1;
            if (this.totalJobs.get()==0) return 1;
            int active = 0;
            long totalWeight = 0;
            int shiftFactor = ((ctx.shiftFactor++)&Integer.MAX_VALUE)%services.length;//We cycle and shift the starting service when choosing to prevent bias
            Service selectedService = null;
            for (int i = 0; i < services.length; i++) {
                var service = services[(i+shiftFactor)%services.length];
                if (!service.isLive()) {
                    Thread.yield();
                    continue outer;//We need to refetch the array and start over
                }
                if (service.limiter!=null && !service.limiter.getAsBoolean()) {
                    limited = true;
                    continue;
                }
                long jc = service.numJobs();
                if (jc == 0) continue;
                active++;
                selectedService = service;
                totalWeight += jc * service.weight;
            }
            if (totalWeight == 0) return limited ? 3 : 2;

            // 只有一个可运行服务时直接执行，省去第二轮遍历。
            if (active > 1) {
                selectedService = null;
                long sample = ctx.rand(totalWeight);
                for (int i = 0; i < services.length; i++) {
                    var service = services[(i + shiftFactor) % services.length];
                    if (service.limiter != null && !service.limiter.getAsBoolean()) continue;
                    sample -= service.numJobs() * service.weight;
                    if (sample < 0) {
                        selectedService = service;
                        break;
                    }
                }
            }

            if (selectedService == null || !selectedService.isLive()) {
                continue;//Failed to select a live service, try again
            }

            if (!selectedService.runJob()) {
                //We failed to run the service, try again
                continue;
            }
            // 任务许可由 Service 在 finally 中结算，包含异常退出。
            break;
        }
        return 0;
    }

    public void shutdown() {
        if (this.isShutdown) {
            throw new IllegalStateException("Service manager already shutdown");
        }
        this.isShutdown = true;
        while (this.services.length != 0) {
            synchronized (this) {
                for (var s : this.services) {
                    if (s.isLive()) {
                        throw new IllegalStateException("Service '" + s.name + "' was not in shutdown when manager shutdown");
                    }
                }
            }
            if (this.services.length != 0) java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
        while (this.totalJobs.get()!=0) {
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L);
        }
    }

    synchronized void removeService(Service service) {
        var services = this.services;
        var newServices = new Service[services.length-1];
        int j = 0;
        for (int i = 0; i < services.length; i++) {
            if (services[i] != service) {
                newServices[j++] = services[i];
            }
        }
        if (j != newServices.length) {
            throw new IllegalStateException("Could not find the service in the services array");
        }

        this.services = newServices;
    }

    void registerJob() {
        this.totalJobs.incrementAndGet();
    }

    void wakeWorker() {
        this.jobRelease.accept(1);
    }

    void remJobs(int remaining) {

        if (this.totalJobs.addAndGet(-remaining)<0) {
            throw new IllegalStateException("total jobs <0");
        }
    }

    void handleException(Service service, Exception exception) {
        Logger.error("Service '"+service.name+"' on thread '"+Thread.currentThread().getName()+"' had an exception", exception);
    }
}
