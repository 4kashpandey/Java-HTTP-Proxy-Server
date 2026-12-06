package com.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProxyConfigTest {

    @Test
    void cliFlagsOverrideEnvAndProperties(@TempDir Path tempDir) throws Exception {
        Path propsFile = tempDir.resolve("proxy.properties");
        Files.writeString(propsFile, """
                proxy.port=7070
                proxy.threads=4
                proxy.cache.capacity=50
                proxy.cache.ttlMillis=12000
                """);

        Map<String, String> env = Map.of(
                "PROXY_PORT", "8181",
                "PROXY_THREADS", "8"
        );

        String[] args = {
                "--config", propsFile.toString(),
                "--port", "9090",
                "--max-cache-bytes", "2048"
        };

        ProxyConfig config = ProxyConfig.fromArgs(args, env);
        assertEquals(9090, config.getPort());
        assertEquals(8, config.getThreadPoolSize());
        assertEquals(50, config.getCacheCapacity());
        assertEquals(12_000L, config.getDefaultTtlMillis());
        assertEquals(2048, config.getMaxCacheableBytes());
    }

    @Test
    void supportsPositionalPortArgument() throws Exception {
        ProxyConfig config = ProxyConfig.fromArgs(new String[]{"9999"}, Map.of());
        assertEquals(9999, config.getPort());
    }
}
