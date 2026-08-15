package com.urlshortener.service;

import com.urlshortener.codec.Base62;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;

/**
 * Phase 1: the obvious implementation, and the one nearly every tutorial ships.
 *
 * <p>Pick 7 random base62 characters and hope. When the hope fails, the unique constraint
 * catches it and the caller retries.
 *
 * <h2>Why this is worse than it looks</h2>
 *
 * The collision probability per insert is {@code rows / 62^7}. With 3.5 trillion slots and
 * a few million links, that is tiny, so the design looks fine in a demo and stays fine for
 * a long time. The problems are the ones a demo cannot show you:
 *
 * <ul>
 *   <li><b>Every insert becomes a read-modify-write.</b> The database has to check the
 *       unique index before it can accept the row. That cost is paid on all inserts, not
 *       just the colliding ones.</li>
 *   <li><b>The failure mode is correlated, not independent.</b> Collisions do not arrive
 *       evenly; they arrive when the table is largest and the traffic is heaviest. Retries
 *       pile onto an already-loaded index — the classic case of a system whose recovery
 *       mechanism fires hardest exactly when it can least afford to.</li>
 *   <li><b>The retry loop is unbounded in principle.</b> You cap it at N and then have to
 *       answer "what do we return when all N fail?" — a question the Phase 2 design does
 *       not have to answer at all, because it cannot get there.</li>
 *   <li><b>You cannot prove anything about it.</b> The best available statement is "unlikely".
 *       Phase 2 upgrades that to "impossible", and impossible needs no monitoring.</li>
 * </ul>
 *
 * <p>Kept in the codebase permanently, behind a property, so the Phase 2 concurrency test
 * can run against both and print the retry counts side by side.
 */
@Component
@ConditionalOnProperty(name = "app.code-generator", havingValue = "random", matchIfMissing = true)
public class RandomRetryCodeGenerator implements CodeGenerator {

    private final SecureRandom random = new SecureRandom();
    private final int codeLength;

    public RandomRetryCodeGenerator(@Value("${app.code-length:7}") int codeLength) {
        this.codeLength = codeLength;
    }

    @Override
    public String generate(long linkId) {
        // linkId is deliberately unused. The generator has no idea what row it is naming,
        // which is precisely why it cannot promise the name is free.
        char[] buf = new char[codeLength];
        for (int i = 0; i < codeLength; i++) {
            buf[i] = Base62.ALPHABET.charAt(random.nextInt(Base62.BASE));
        }
        return new String(buf);
    }

    @Override
    public boolean mayCollide() {
        return true;
    }

    @Override
    public String name() {
        return "random-retry";
    }
}
