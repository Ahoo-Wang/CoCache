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

package me.ahoo.cocache.api;

import me.ahoo.cocache.api.spi.Digest;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Java 调用方对 {@link ConditionalGet} 与 {@link ConditionalGet.Current} 的穷尽 {@code switch}，
 * 以及 {@link Store#getRemoteWithDigest} 与 {@link AsyncStore#getRemoteWithDigest} 的默认方法委托。
 */
class JavaConditionalGetTest {
    private static String describe(ConditionalGet<String> result) {
        return switch (result) {
            case ConditionalGet.Present<String> present -> "present:" + present.getValue();
            case ConditionalGet.Absent absent -> "absent";
            case ConditionalGet.Unchanged unchanged -> "unchanged";
        };
    }

    private static String describe(ConditionalGet.Current<String> current) {
        return switch (current) {
            case ConditionalGet.Present<String> present -> "present:" + present.getValue();
            case ConditionalGet.Absent absent -> "absent";
        };
    }

    @SuppressWarnings("unchecked")
    private static Store<String, String> storeReturning(Function<String, ConditionalGet<String>> answer) {
        return (Store<String, String>) Proxy.newProxyInstance(
            Store.class.getClassLoader(),
            new Class<?>[]{Store.class},
            (proxy, method, args) -> {
                if (method.isDefault()) {
                    return InvocationHandler.invokeDefault(proxy, method, args);
                }
                if ("getIfChanged".equals(method.getName()) && args != null && args.length == 2 && args[1] == null) {
                    return answer.apply((String) args[0]);
                }
                throw new AssertionError("Unexpected call: " + method);
            }
        );
    }

    @SuppressWarnings("unchecked")
    private static AsyncStore<String, String> asyncStoreReturning(
        Function<String, CompletableFuture<ConditionalGet<String>>> answer
    ) {
        return (AsyncStore<String, String>) Proxy.newProxyInstance(
            AsyncStore.class.getClassLoader(),
            new Class<?>[]{AsyncStore.class},
            (proxy, method, args) -> {
                if (method.isDefault()) {
                    return InvocationHandler.invokeDefault(proxy, method, args);
                }
                if ("getIfChanged".equals(method.getName()) && args != null && args.length == 2 && args[1] == null) {
                    return answer.apply((String) args[0]);
                }
                throw new AssertionError("Unexpected call: " + method);
            }
        );
    }

    @Test
    void switchesAreExhaustive() {
        Digest digest = Digest.ofPayload("v".getBytes());
        ConditionalGet.Current<String> present = new ConditionalGet.Present<>("v", digest);
        ConditionalGet.Current<String> absent = ConditionalGet.Absent.INSTANCE;
        assertEquals("present:v", describe(present));
        assertEquals("absent", describe(absent));
        assertEquals("present:v", describe((ConditionalGet<String>) present));
        assertEquals("absent", describe((ConditionalGet<String>) absent));
        assertEquals("unchanged", describe(ConditionalGet.Unchanged.INSTANCE));
    }

    @Test
    void storeDefaultDelegatesToGetIfChangedWithNullKnown() {
        Digest digest = Digest.ofPayload("v".getBytes());
        ConditionalGet.Present<String> present = new ConditionalGet.Present<>("v", digest);
        Store<String, String> store = storeReturning(key -> switch (key) {
            case "present" -> present;
            case "absent" -> ConditionalGet.Absent.INSTANCE;
            default -> ConditionalGet.Unchanged.INSTANCE;
        });

        assertEquals(present, store.getRemoteWithDigest("present"));
        assertEquals(ConditionalGet.Absent.INSTANCE, store.getRemoteWithDigest("absent"));
        assertThrows(IllegalStateException.class, () -> store.getRemoteWithDigest("broken"));
    }

    @Test
    void asyncStoreDefaultDelegatesToGetIfChangedWithNullKnown() {
        Digest digest = Digest.ofPayload("v".getBytes());
        ConditionalGet.Present<String> present = new ConditionalGet.Present<>("v", digest);
        AsyncStore<String, String> asyncStore = asyncStoreReturning(key -> CompletableFuture.completedFuture(
            switch (key) {
                case "present" -> present;
                case "absent" -> ConditionalGet.Absent.INSTANCE;
                default -> ConditionalGet.Unchanged.INSTANCE;
            }
        ));

        assertEquals(present, asyncStore.getRemoteWithDigest("present").join());
        assertEquals(ConditionalGet.Absent.INSTANCE, asyncStore.getRemoteWithDigest("absent").join());
        CompletionException error = assertThrows(
            CompletionException.class,
            () -> asyncStore.getRemoteWithDigest("broken").join()
        );
        assertInstanceOf(IllegalStateException.class, error.getCause());
    }
}
