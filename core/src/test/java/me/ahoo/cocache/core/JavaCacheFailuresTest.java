/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.cocache.core;

import me.ahoo.cocache.api.CacheReadException;
import me.ahoo.cocache.api.CacheWriteException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Java 调用方对 {@link CacheFailures} 静态重载的解析与行为验证：
 * {@code recoverTransient(() -> ..., e -> ...)} 与 {@code recoverTransient(stage, e -> ...)} 不存在 {@code javac} 重载歧义。
 */
class JavaCacheFailuresTest {
    private static final ForeignFormatException FOREIGN =
        new ForeignFormatException("c", "cocache:c:k", 0, 2, null);

    @Test
    void syncRecoverTransientHasNoOverloadAmbiguityAndUnwraps() {
        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        String hit = CacheFailures.recoverTransient(() -> "hit", e -> {
            fallbackCalled.set(true);
            return "fallback";
        });
        assertEquals("hit", hit);
        assertFalse(fallbackCalled.get());

        String nullableHit = CacheFailures.recoverTransient(() -> (String) null, e -> {
            fallbackCalled.set(true);
            return "fallback";
        });
        assertNull(nullableHit);
        assertFalse(fallbackCalled.get());

        SourceLoadTimeoutException timeout = new SourceLoadTimeoutException("c", Duration.ofSeconds(1));
        AtomicReference<Throwable> seen = new AtomicReference<>();
        String recovered = CacheFailures.recoverTransient(() -> {
            throw new CompletionException(timeout);
        }, e -> {
            seen.set(e);
            return "fallback";
        });
        assertEquals("fallback", recovered);
        assertSame(timeout, seen.get());

        String recoveredNull = CacheFailures.recoverTransient(() -> {
            throw new CacheReadException("c", "read", new IllegalStateException("L1 down"));
        }, e -> null);
        assertNull(recoveredNull);

        assertTrue(CacheFailures.isTransient(timeout));
        assertFalse(CacheFailures.isTransient(new CacheReadException("c", "read", FOREIGN)));
    }

    @Test
    void syncRecoverTransientRethrowsNonTransientAndErrorUntouched() {
        CacheReadException unreadable = new CacheReadException("c", "read", FOREIGN);
        CompletionException wrappedUnreadable = new CompletionException(unreadable);
        CancellationException cancelled = new CancellationException("cancelled");
        IllegalArgumentException badArg = new IllegalArgumentException("bad key");
        UnsupportedOperationException readOnly = new UnsupportedOperationException("read-only");
        IllegalStateException loaderError = new IllegalStateException("loader boom");

        RuntimeException[] nonTransient = {
            unreadable,
            wrappedUnreadable,
            cancelled,
            badArg,
            readOnly,
            loaderError,
        };
        for (RuntimeException failure : nonTransient) {
            AtomicBoolean fallbackCalled = new AtomicBoolean(false);
            RuntimeException thrown = assertThrows(RuntimeException.class, () ->
                CacheFailures.recoverTransient(() -> {
                    throw failure;
                }, e -> {
                    fallbackCalled.set(true);
                    return "fallback";
                })
            );
            assertSame(failure, thrown);
            assertFalse(fallbackCalled.get());
        }

        AssertionError fatal = new AssertionError("fatal");
        AtomicBoolean errorFallbackCalled = new AtomicBoolean(false);
        AssertionError thrownError = assertThrows(AssertionError.class, () ->
            CacheFailures.recoverTransient(() -> {
                throw fatal;
            }, e -> {
                errorFallbackCalled.set(true);
                return "fallback";
            })
        );
        assertSame(fatal, thrownError);
        assertFalse(errorFallbackCalled.get());

        IllegalStateException fallbackFailure = new IllegalStateException("fallback boom");
        IllegalStateException thrownFallback = assertThrows(IllegalStateException.class, () ->
            CacheFailures.recoverTransient(() -> {
                throw new CacheWriteException("c", "put", new IllegalStateException("down"), true);
            }, e -> {
                throw fallbackFailure;
            })
        );
        assertSame(fallbackFailure, thrownFallback);
    }

    @Test
    void asyncRecoverTransientRecoversAndPreservesUnwrappedNonTransient() {
        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        CompletableFuture<String> ok = CacheFailures.recoverTransient(
            CompletableFuture.completedFuture("ok"),
            e -> {
                fallbackCalled.set(true);
                return "fallback";
            }
        );
        assertEquals("ok", ok.join());
        assertFalse(fallbackCalled.get());

        CacheReadException readError = new CacheReadException("c", "read", new IllegalStateException("L1 down"));
        CompletionStage<String> failedTransient =
            CompletableFuture.failedFuture(new ExecutionException(new CompletionException(readError)));
        AtomicReference<Throwable> seen = new AtomicReference<>();
        CompletableFuture<String> recovered = CacheFailures.recoverTransient(failedTransient, e -> {
            seen.set(e);
            return "stale";
        });
        assertEquals("stale", recovered.join());
        assertSame(readError, seen.get());

        CacheReadException unreadable = new CacheReadException("c", "read", FOREIGN);
        AtomicBoolean nonTransientFallbackCalled = new AtomicBoolean(false);
        CompletableFuture<String> failedPermanent = CacheFailures.recoverTransient(
            CompletableFuture.<String>failedFuture(new CompletionException(unreadable)),
            e -> {
                nonTransientFallbackCalled.set(true);
                return "stale";
            }
        );
        CompletionException joined = assertThrows(CompletionException.class, failedPermanent::join);
        assertSame(unreadable, joined.getCause());
        assertFalse(nonTransientFallbackCalled.get());
    }

    @Test
    void asyncRecoverTransientComposeRecoversAndPreservesUnwrappedNonTransient() {
        AtomicBoolean fallbackCalled = new AtomicBoolean(false);
        CompletableFuture<String> ok = CacheFailures.recoverTransientCompose(
            CompletableFuture.completedFuture("ok"),
            e -> {
                fallbackCalled.set(true);
                return CompletableFuture.completedFuture("fallback");
            }
        );
        assertEquals("ok", ok.join());
        assertFalse(fallbackCalled.get());

        SourceLoadTimeoutException timeout = new SourceLoadTimeoutException("c", Duration.ofSeconds(1));
        AtomicReference<Throwable> seen = new AtomicReference<>();
        CompletableFuture<String> recovered = CacheFailures.recoverTransientCompose(
            CompletableFuture.<String>failedFuture(new CompletionException(timeout)),
            e -> {
                seen.set(e);
                return CompletableFuture.completedFuture("async-fallback");
            }
        );
        assertEquals("async-fallback", recovered.join());
        assertSame(timeout, seen.get());

        IllegalStateException loaderError = new IllegalStateException("loader boom");
        AtomicBoolean nonTransientFallbackCalled = new AtomicBoolean(false);
        CompletableFuture<String> failedPermanent = CacheFailures.recoverTransientCompose(
            CompletableFuture.<String>failedFuture(new CompletionException(loaderError)),
            e -> {
                nonTransientFallbackCalled.set(true);
                return CompletableFuture.completedFuture("async-fallback");
            }
        );
        CompletionException joined = assertThrows(CompletionException.class, failedPermanent::join);
        assertSame(loaderError, joined.getCause());
        assertFalse(nonTransientFallbackCalled.get());

        IllegalStateException asyncFallbackError = new IllegalStateException("fallback stage failed");
        CompletableFuture<String> failedFallback = CacheFailures.recoverTransientCompose(
            CompletableFuture.<String>failedFuture(timeout),
            e -> CompletableFuture.failedFuture(asyncFallbackError)
        );
        CompletionException fallbackJoined = assertThrows(CompletionException.class, failedFallback::join);
        assertSame(asyncFallbackError, fallbackJoined.getCause());
    }
}
