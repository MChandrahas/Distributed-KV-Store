package com.distributed.kv;

import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.netty.channel.ChannelOption;
import java.security.Security;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Opens gRPC connections that notice quickly when a node is gone. A killed pod's address does not
 * refuse connections, it goes silent, and its replacement comes back on a different one.
 */
final class Channels {
    private static final int CONNECT_MILLIS = 500;

    // Otherwise gRPC prints a stack trace every time a node that is down cannot be found.
    private static final Logger GRPC_LOG = Logger.getLogger("io.grpc");

    static {
        GRPC_LOG.setLevel(Level.SEVERE);
        // Java and gRPC each remember a name's address for 30 seconds by default.
        Security.setProperty("networkaddress.cache.ttl", "1");
        Security.setProperty("networkaddress.cache.negative.ttl", "1");
        System.setProperty("networkaddress.cache.ttl", "1");
    }

    private Channels() {}

    static ManagedChannel open(String address) {
        return NettyChannelBuilder.forTarget(address).usePlaintext()
                .withOption(ChannelOption.CONNECT_TIMEOUT_MILLIS, CONNECT_MILLIS)
                .keepAliveTime(2, TimeUnit.SECONDS).keepAliveTimeout(2, TimeUnit.SECONDS)
                .build();
    }
}
