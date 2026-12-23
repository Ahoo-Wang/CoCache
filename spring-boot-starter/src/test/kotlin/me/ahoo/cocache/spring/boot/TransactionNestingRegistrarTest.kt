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

package me.ahoo.cocache.spring.boot

import io.mockk.confirmVerified
import io.mockk.mockk
import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import org.springframework.transaction.ConfigurableTransactionManager
import org.springframework.transaction.PlatformTransactionManager

/**
 * [TransactionNestingRegistrar] 只给绑定线程、可以登记监听器的事务管理器登记，其余的 bean 原样返回。
 */
class TransactionNestingRegistrarTest {
    @Test
    fun otherTransactionManagersAreLeftAlone() {
        val notConfigurable = mockk<PlatformTransactionManager>()
        // 响应式事务管理器同样是 ConfigurableTransactionManager，它的事务不绑定线程
        val notThreadBound = mockk<ConfigurableTransactionManager>()
        val registrar = TransactionNestingRegistrar()
        listOf(notConfigurable, notThreadBound, "bean").forEach { bean ->
            registrar.postProcessAfterInitialization(bean, "bean").assert().isSameAs(bean)
        }
        confirmVerified(notConfigurable, notThreadBound)
    }
}
