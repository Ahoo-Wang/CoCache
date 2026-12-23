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

import me.ahoo.cocache.spring.tx.TransactionNestingListener
import org.springframework.beans.factory.config.BeanPostProcessor
import org.springframework.transaction.ConfigurableTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * 给每个事务管理器登记 [TransactionNestingListener]。应用只有一个事务管理器时监听器不记录事务：嵌套在另一个事务管理器的事务中的情形
 * 不存在，不必为每个写事务注册一个同步；它仍然告知 CoCache 事务即将提交（[TransactionNestingListener.beforeCommit]）。
 *
 * 用 bean 后处理器，不在全部单例创建之后查找：延迟创建的事务管理器（`@Lazy`、`spring.main.lazy-initialization`）同样登记得到，
 * 也不会为了查找而提前创建它。第二个事务管理器在第一个的事务中才创建时，那个已经开始的事务没有记录，从下一个事务起生效。响应式事务管理器（它同样是 [ConfigurableTransactionManager]）的事务不绑定线程，不在此列。
 */
internal class TransactionNestingRegistrar : BeanPostProcessor {
    private val managers = AtomicInteger()

    override fun postProcessAfterInitialization(bean: Any, beanName: String): Any {
        if (bean is PlatformTransactionManager && bean is ConfigurableTransactionManager) {
            managers.incrementAndGet()
            bean.addListener(TransactionNestingListener(bean) { managers.get() > 1 })
        }
        return bean
    }
}
