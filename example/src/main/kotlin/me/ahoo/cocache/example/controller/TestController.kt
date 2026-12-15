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

package me.ahoo.cocache.example.controller

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.ahoo.cocache.api.Cache
import me.ahoo.cocache.api.join.JoinValue
import me.ahoo.cocache.example.cache.UserCache
import me.ahoo.cocache.example.cache.UserExtendInfoJoinCache
import me.ahoo.cocache.example.model.User
import me.ahoo.cocache.example.model.UserExtendInfo
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.cache.annotation.Cacheable
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import reactor.core.publisher.Mono
import java.util.UUID

/**
 * WebFlux 控制器示例：经挂起视图非阻塞读写缓存，避免阻塞 Netty 事件循环线程。
 */
@RestController
@RequestMapping("test")
class TestController(
    userCache: UserCache,
    private val userExtendInfoJoinCache: UserExtendInfoJoinCache,
    @Qualifier("product")
    productCache: Cache<String, String>,
) {
    private val users = userCache.suspending()
    private val products = productCache.suspending()

    @GetMapping("{id}")
    suspend fun get(@PathVariable id: String): User? = users.get(id)

    @PostMapping("{id}")
    suspend fun set(@PathVariable id: String): String {
        val user = User(id, UUID.randomUUID().toString())
        users.put(user.id, user)
        return user.id
    }

    /**
     * 先更新数据源，再失效（事务内用 `TransactionalInvalidator` 登记到提交之后）。
     */
    @DeleteMapping("{id}")
    suspend fun invalidate(@PathVariable id: String) = users.invalidate(id)

    @GetMapping("product/{id}")
    suspend fun product(@PathVariable id: String): String? = products.get(id)

    /**
     * 组合视图：做的就是两次批量读取（扩展信息一次 `getAll`，去重后的 userId 一次 `getAll`）。
     * `JoinCache` 仅提供同步接口，在 WebFlux 中切到 `Dispatchers.IO` 执行，避免阻塞事件循环线程。
     */
    @GetMapping("extend")
    suspend fun extendInfos(@RequestParam ids: List<String>): List<JoinValue<UserExtendInfo, String, User>> =
        withContext(Dispatchers.IO) {
            userExtendInfoJoinCache.getAll(ids).values.toList()
        }

    /**
     * Spring Cache 注解：`sync = true` 时经 `retrieve` 走异步视图受 lease 与失效戳保护地回源；
     * key 必须与缓存的 key 类型一致（这里是 String）。返回 `Mono` 以在 WebFlux 中非阻塞执行。
     */
    @Cacheable(cacheNames = ["UserCache"], key = "#id", sync = true)
    @GetMapping("spring/{id}")
    fun getBySpring(@PathVariable id: String, name: String?): Mono<User> =
        Mono.fromSupplier { User(id, name ?: UUID.randomUUID().toString()) }
}
