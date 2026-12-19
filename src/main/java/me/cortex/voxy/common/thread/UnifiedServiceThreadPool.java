package me.cortex.voxy.common.thread;


import java.util.ArrayList;
import java.util.List;

public class UnifiedServiceThreadPool {
    public final ServiceManager serviceManager;
    public final MultiThreadPrioritySemaphore groupSemaphore;

    private final MultiThreadPrioritySemaphore.Block selfBlock;
    private final ThreadGroup dedicatedPool;
    private final List<Thread> threads = new ArrayList<>();
    private int threadId = 0;

    public UnifiedServiceThreadPool() {
        this.dedicatedPool = new ThreadGroup("Voxy Dedicated Service");
        this.serviceManager = new ServiceManager(this::release);
        this.groupSemaphore = new MultiThreadPrioritySemaphore(this.serviceManager::tryRunAJob);

        this.selfBlock = this.groupSemaphore.createBlock();
    }

    private final void release(int i) {this.groupSemaphore.pooledRelease(i);}

    public synchronized boolean setNumThreads(int threads) {
        if (threads < 0) throw new IllegalArgumentException("Negative thread count");
        synchronized (this.threads) {
            int diff = threads - this.threads.size();
            if (diff==0) return false;//Already correct
            if (diff<0) {//Remove threads
                this.selfBlock.release(-diff);
            } else {//Add threads
                for (int i = 0; i < diff; i++) {
                    var t = new Thread(this.dedicatedPool, this::workerThread, "Dedicated Voxy Worker #"+(this.threadId++));
                    t.setPriority(3);
                    t.setDaemon(true);
                    this.threads.add(t);
                    t.start();
                }
            }
        }
        awaitCount(threads);
        return true;
    }

    private void awaitCount(int target) {
        boolean interrupted = false;
        synchronized (this.threads) {
            while (this.threads.size() != target) {
                try {
                    this.threads.wait();
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private void workerThread() {
        try {
            this.selfBlock.acquire();
        } finally {
            synchronized (this.threads) {
                this.threads.remove(Thread.currentThread());
                this.threads.notifyAll();
            }
        }
    }

    public synchronized void shutdown() {
        this.serviceManager.shutdown();
        synchronized (this.threads) {
            this.selfBlock.release(this.threads.size());
        }
        awaitCount(0);
        this.selfBlock.free();
    }
}
