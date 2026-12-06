package com.proxy;

import javax.management.JMException;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Master TCP server loop that accepts client connections and dispatches them to a bounded worker pool.
 */
public class ProxyServer implements Runnable {

    private static final Logger LOGGER = Logger.getLogger(ProxyServer.class.getName());

    private final ProxyConfig config;
    private final HttpCache cache;
    private final ProxyMetrics metrics;
    private final ExecutorService threadPool;
    private final CountDownLatch readyLatch = new CountDownLatch(1);

    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private volatile int boundPort;
    private ObjectName mBeanName;

    public ProxyServer(ProxyConfig config, HttpCache cache) {
        this.config = config;
        this.cache = cache;
        this.metrics = new ProxyMetrics(cache);
        this.threadPool = Executors.newFixedThreadPool(config.getThreadPoolSize());
        this.boundPort = config.getPort();
    }

    public ProxyServer(ProxyConfig config) {
        this(config, new HttpCache(config.getCacheCapacity(), config.getDefaultTtlMillis()));
    }

    public ProxyServer(int port, HttpCache cache) {
        this(ProxyConfig.builder()
                .port(port)
                .cacheCapacity(cache.getMaxCapacity())
                .defaultTtlMillis(cache.getDefaultTtlMillis())
                .build(), cache);
    }

    public ProxyServer(int port) {
        this(ProxyConfig.builder().port(port).build());
    }

    public ProxyServer() {
        this(ProxyConfig.defaults());
    }

    public static void main(String[] args) {
        for (String arg : args) {
            if ("--help".equals(arg) || "-h".equals(arg)) {
                System.out.print(ProxyConfig.usage());
                return;
            }
        }

        ProxyConfig config;
        try {
            config = ProxyConfig.fromArgs(args);
        } catch (Exception e) {
            System.err.println("Configuration error: " + e.getMessage());
            System.err.print(ProxyConfig.usage());
            System.exit(1);
            return;
        }

        ProxyServer server = new ProxyServer(config);
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "ProxyServer-ShutdownHook"));
        server.run();
    }

    /**
     * Starts the server on a background daemon thread and blocks until the listening socket is bound.
     */
    public Thread startAsync() throws InterruptedException {
        Thread thread = new Thread(this, "ProxyServer-Main");
        thread.setDaemon(true);
        thread.start();
        if (!readyLatch.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("ProxyServer failed to bind within 5 seconds");
        }
        return thread;
    }

    @Override
    public void run() {
        running = true;
        try {
            serverSocket = new ServerSocket(config.getPort());
            boundPort = serverSocket.getLocalPort();
            registerMBean();
            readyLatch.countDown();

            LOGGER.log(Level.INFO,
                    "ProxyServer listening on port {0} (threads={1}, cacheCapacity={2}, defaultTtlMs={3})",
                    new Object[]{boundPort, config.getThreadPoolSize(), config.getCacheCapacity(), config.getDefaultTtlMillis()});

            while (running) {
                try {
                    Socket clientSocket = serverSocket.accept();
                    threadPool.submit(new ClientHandler(clientSocket, cache, config, metrics, boundPort));
                } catch (SocketException se) {
                    if (!running) {
                        LOGGER.info("ProxyServer listening socket closed.");
                        break;
                    }
                    LOGGER.log(Level.WARNING, "Socket exception accepting client: {0}", se.getMessage());
                } catch (IOException e) {
                    if (running) {
                        LOGGER.log(Level.WARNING, "Error accepting connection: {0}", e.getMessage());
                    }
                }
            }
        } catch (IOException e) {
            readyLatch.countDown();
            LOGGER.log(Level.SEVERE, "Could not bind ServerSocket on port " + config.getPort(), e);
        } finally {
            stop();
        }
    }

    public synchronized void stop() {
        if (!running && serverSocket == null) {
            return;
        }
        running = false;
        LOGGER.info("Shutting down ProxyServer...");

        if (serverSocket != null) {
            if (!serverSocket.isClosed()) {
                try {
                    serverSocket.close();
                } catch (IOException e) {
                    LOGGER.log(Level.FINE, "Error closing server socket: {0}", e.getMessage());
                }
            }
            serverSocket = null;
        }

        unregisterMBean();

        threadPool.shutdown();
        try {
            if (!threadPool.awaitTermination(5, TimeUnit.SECONDS)) {
                threadPool.shutdownNow();
            }
        } catch (InterruptedException e) {
            threadPool.shutdownNow();
            Thread.currentThread().interrupt();
        }

        LOGGER.info("ProxyServer stopped.");
    }

    private void registerMBean() {
        try {
            MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
            ObjectName name = new ObjectName("com.proxy:type=ProxyMetrics,port=" + boundPort);
            if (mbs.isRegistered(name)) {
                mbs.unregisterMBean(name);
            }
            mbs.registerMBean(metrics, name);
            this.mBeanName = name;
        } catch (JMException e) {
            LOGGER.log(Level.WARNING, "Failed to register JMX ProxyMetrics MBean: {0}", e.getMessage());
        }
    }

    private void unregisterMBean() {
        if (mBeanName == null) {
            return;
        }
        try {
            MBeanServer mbs = ManagementFactory.getPlatformMBeanServer();
            if (mbs.isRegistered(mBeanName)) {
                mbs.unregisterMBean(mBeanName);
            }
        } catch (JMException e) {
            LOGGER.log(Level.FINE, "Failed to unregister JMX MBean: {0}", e.getMessage());
        } finally {
            mBeanName = null;
        }
    }

    public int getPort() {
        return boundPort;
    }

    public ProxyConfig getConfig() {
        return config;
    }

    public HttpCache getCache() {
        return cache;
    }

    public ProxyMetrics getMetrics() {
        return metrics;
    }
}
