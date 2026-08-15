package com.urlshortener.config;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * Two Redis connection factories, because two workloads want opposite timeouts.
 *
 * <h2>The bug this exists to fix</h2>
 *
 * The analytics worker calls {@code XREADGROUP ... BLOCK 2000}, which deliberately parks on
 * the server for up to two seconds waiting for entries. The hot path wants a 500ms client
 * timeout so that a stalled Redis degrades a redirect quickly instead of hanging it.
 *
 * <p>With one shared connection factory those requirements are contradictory, and the
 * contradiction is silent until runtime: every single {@code XREADGROUP} died with
 * {@code RedisCommandTimeoutException: Command timed out after 500 millisecond(s)}, because
 * the client gave up at 500ms on a command designed to take 2,000ms. The stream filled, the
 * pending list grew, nothing was ever acknowledged, and no request-path metric showed
 * anything wrong — the redirects were all fine.
 *
 * <p>The general rule: <b>a blocking command needs a client timeout longer than the longest
 * time it is allowed to block.</b> Sharing a connection pool between blocking and
 * non-blocking work forces one timeout to be wrong for one of them.
 *
 * <p>Both factories are declared explicitly here rather than letting one be auto-configured.
 * Spring Boot creates its own {@code RedisConnectionFactory} only when none exists, so
 * defining a second one would have silently replaced the first; declaring both, with the
 * hot-path one marked {@link Primary}, keeps the wiring obvious.
 */
@Configuration
public class RedisConfig {

    /**
     * Hot path. Short timeout on purpose: if Redis is slow, we want to find out in
     * milliseconds and fall through to the database, not hold a request thread hostage.
     */
    @Bean
    @Primary
    public LettuceConnectionFactory redisConnectionFactory(RedisProperties props) {
        return factory(props, props.getTimeout() != null ? props.getTimeout() : Duration.ofMillis(500));
    }

    /**
     * Analytics worker. Long timeout, because its commands block by design.
     *
     * <p>Comfortably above the configured {@code block-timeout-ms} so a normal empty-stream
     * wait completes as a legitimate "nothing to read" rather than an exception.
     */
    @Bean
    public LettuceConnectionFactory blockingRedisConnectionFactory(RedisProperties props) {
        return factory(props, Duration.ofSeconds(30));
    }

    /**
     * The @Qualifier is load-bearing. Without it Spring resolves this parameter by type,
     * finds two {@code LettuceConnectionFactory} beans, and picks the {@link Primary} one —
     * quietly handing the worker the 500ms hot-path factory and reproducing the exact
     * timeout bug this class was written to fix, with no warning at startup.
     */
    @Bean
    public StringRedisTemplate blockingRedisTemplate(
            @Qualifier("blockingRedisConnectionFactory") LettuceConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    private static LettuceConnectionFactory factory(RedisProperties props, Duration commandTimeout) {
        RedisStandaloneConfiguration server =
                new RedisStandaloneConfiguration(props.getHost(), props.getPort());
        if (props.getPassword() != null) {
            server.setPassword(props.getPassword());
        }
        server.setDatabase(props.getDatabase());

        // The CONNECT timeout is a separate setting from the command timeout, and forgetting
        // it is how "we handle Redis being down" turns out to be false.
        //
        // Measured with Redis stopped: redirects still returned a correct 302, and took
        // 120 SECONDS each. The 500ms command timeout never applied, because there was no
        // connection to send a command on — the request was stuck in connection
        // establishment, which has its own timeout entirely.
        //
        // A command timeout bounds how long a healthy server may take to answer. A connect
        // timeout bounds how long an unreachable one may take to fail. You need both, and
        // only the second one matters during an outage.
        ClientOptions options = ClientOptions.builder()
                .socketOptions(SocketOptions.builder()
                        .connectTimeout(Duration.ofMillis(200))
                        .build())
                // Do not let commands queue up while the client is reconnecting. The default
                // buffers them and replays on reconnect, which is lovely for a job queue and
                // wrong for a hot path: it converts an outage into a backlog of requests that
                // all resolve at once, long after anyone stopped waiting.
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .build();

        LettuceClientConfiguration client = LettuceClientConfiguration.builder()
                .commandTimeout(commandTimeout)
                .clientOptions(options)
                .build();

        return new LettuceConnectionFactory(server, client);
    }
}
