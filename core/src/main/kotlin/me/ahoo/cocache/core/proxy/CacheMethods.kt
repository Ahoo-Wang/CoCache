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

package me.ahoo.cocache.core.proxy

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import kotlin.coroutines.Continuation

/**
 * 启动时校验接口式声明中的抽象方法。
 *
 * 代理（`CacheProxies`）按接口继承的可声明类型（[apiType]）把调用转发给引擎或它的视图：同步类型按方法名与参数个数分派，视图类型
 * 调用匹配的视图方法（[counterpartOf]）。用户接口重新声明（或重载）的抽象方法如果参数类型或返回类型（挂起方法是结果类型）不兼容，
 * 运行时会以 `ClassCastException` 失败或无法转发；这里在创建缓存时就失败，并指出改为 default 方法。
 */
internal object CacheMethods {
    /**
     * @param apiType 接口继承的可声明类型（`CacheProxies.declaredTypeOf`）
     */
    fun validate(type: Class<*>, apiType: Class<*>) {
        val supported = apiType.methods.toList()
        val arguments = typeArgumentsOf(apiType)
        val unsupported = type.methods.filter { method ->
            Modifier.isAbstract(method.modifiers) &&
                !method.declaringClass.isAssignableFrom(apiType) &&
                !isObjectMethod(method) &&
                supported.none { matches(method, it, arguments) }
        }
        check(unsupported.isEmpty()) {
            "Cache interface[${type.name}] declares abstract methods that do not match any " +
                "${apiType.simpleName} method: ${unsupported.map { signature(it) }}; declare them as default methods."
        }
    }

    /**
     * [method] 是否是用户接口重新声明的 `Object` 方法：签名与 `equals(Object): boolean`、`hashCode(): int`、`toString(): String`
     * 之一完全相同（#902）。代理已按 `Object` 的语义处理它们（JDK 代理交给处理器的 `Method` 声明在 `Object` 上），重新声明不是新增的业务方法；
     * 同名的其它重载（如 `equals(String)`）不在此列，仍按业务方法校验。
     */
    fun isObjectMethod(method: Method): Boolean = OBJECT_METHODS.any {
        it.name == method.name && it.returnType == method.returnType && it.parameterTypes.contentEquals(method.parameterTypes)
    }

    private val OBJECT_METHODS: List<Method> = listOf(
        Any::class.java.getMethod("equals", Any::class.java),
        Any::class.java.getMethod("hashCode"),
        Any::class.java.getMethod("toString"),
    )

    /**
     * 用户接口重新声明的抽象方法 [method] 对应的 [apiType] 方法；没有时为 `null`。
     */
    fun counterpartOf(method: Method, apiType: Class<*>): Method? {
        val arguments = typeArgumentsOf(apiType)
        return apiType.methods.firstOrNull { matches(method, it, arguments) }
    }

    /**
     * 参数个数相同，且 [method] 的每个参数都能传给 [target] 的对应参数（擦除后的类型，基本类型按包装类型比较）。
     * 组合视图的代理（`JoinCacheProxies`）用同一条规则。
     */
    fun parametersMatch(method: Method, target: Method): Boolean {
        if (method.parameterCount != target.parameterCount) {
            return false
        }
        return method.parameterTypes.indices.all { index ->
            boxed(target.parameterTypes[index]).isAssignableFrom(boxed(method.parameterTypes[index]))
        }
    }

    /**
     * 同名、参数兼容（[parametersMatch]），交给调用方的结果类型兼容（[resultMatches]）。缓存方法的结果类型按 [arguments]
     * 代入可声明类型中的实参（[resolve]）。
     */
    private fun matches(method: Method, cacheMethod: Method, arguments: Map<Type, Type>): Boolean {
        if (method.name != cacheMethod.name || !parametersMatch(method, cacheMethod)) {
            return false
        }
        val declared = continuationResultOf(method)?.let {
            if (it === INVALID_CONTINUATION_RESULT) {
                return false
            }
            rawOf(it)
        } ?: method.returnType
        val result = resolve(continuationResultOf(cacheMethod) ?: cacheMethod.genericReturnType, arguments)
        return resultMatches(boxed(declared), result)
    }

    /**
     * 挂起方法交给调用方的结果类型：挂起方法擦除后返回 `Object`，结果类型是最后一个参数 `Continuation<in T>` 的 `T`。
     * 不是挂起方法时为 `null`；`Continuation<*>` / `Continuation<out T>` 没有下界（无法安全接收结果）时返回 [INVALID_CONTINUATION_RESULT]。
     */
    private fun continuationResultOf(method: Method): Type? {
        val last = method.genericParameterTypes.lastOrNull()
        if (last !is ParameterizedType || last.rawType != Continuation::class.java) {
            return null
        }
        val result = last.actualTypeArguments[0]
        return if (result is WildcardType) {
            result.lowerBounds.firstOrNull() ?: INVALID_CONTINUATION_RESULT
        } else {
            result
        }
    }

    /**
     * 无下界通配符 `Continuation` 参数（`Continuation<*>` / `Continuation<? extends T>`）的哨兵结果类型。
     */
    private val INVALID_CONTINUATION_RESULT: Type = object : Type {}

    /**
     * 结果类型 [cache] 是可声明类型自己的类型变量（业务泛型，如 `get` 的 `V`）时可以收窄为具体的值类型（`V` → `User`）：
     * 引擎返回的就是解码出的业务值，类型由 spec 与接口的声明保证。其余是固定的返回面（`Map`、`Set`、`Lookup`、`CompletableFuture`、
     * 视图类型等，包括 `SetStore` 中代入为 `Set<E>` 的 `V`）：引擎返回自己的实现类（如 `LinkedHashMap`），只能放宽或相同，
     * 收窄（`Map` → `SortedMap`）会在调用时 `ClassCastException`。`void` 只与 `void` 兼容。
     */
    private fun resultMatches(declared: Class<*>, cache: Type): Boolean {
        if (cache is TypeVariable<*>) {
            return declared != Void::class.java
        }
        val fixed = boxed(rawOf(cache))
        if (declared == Void::class.java || fixed == Void::class.java) {
            return declared == fixed
        }
        return declared.isAssignableFrom(fixed)
    }

    /**
     * 擦除后的类型；类型变量（泛型的用户接口自己的类型参数）不检查，按 `Object`。
     */
    private fun rawOf(type: Type): Class<*> = when (type) {
        is Class<*> -> type
        is ParameterizedType -> type.rawType as Class<*>
        else -> Any::class.java
    }

    /**
     * 可声明类型的父接口的类型变量代入为它在继承链中的实参，直到不再是被代入的类型变量。
     */
    private tailrec fun resolve(type: Type, arguments: Map<Type, Type>): Type {
        val argument = arguments[type] ?: return type
        return resolve(argument, arguments)
    }

    /**
     * [type] 的各级父接口的类型变量在继承链中的直接实参（[type] 自己的类型变量不在其中），由 [resolve] 逐层代入：
     * `SetStore<K, E>` 中 `ReadableCache` 的 `V` 是 `Set<out E>`，`K` 是 `SetStore` 的 `K`。
     */
    private fun typeArgumentsOf(type: Class<*>, arguments: MutableMap<Type, Type> = HashMap()): Map<Type, Type> {
        type.genericInterfaces.filterIsInstance<ParameterizedType>().forEach { parent ->
            val raw = parent.rawType as Class<*>
            raw.typeParameters.zip(parent.actualTypeArguments).forEach { (variable, argument) ->
                arguments[variable] = argument
            }
            typeArgumentsOf(raw, arguments)
        }
        return arguments
    }

    private fun boxed(type: Class<*>): Class<*> {
        if (!type.isPrimitive) {
            return type
        }
        return when (type) {
            Void.TYPE -> Void::class.java
            else -> type.kotlin.javaObjectType
        }
    }

    private fun signature(method: Method): String {
        return "${method.returnType.simpleName} ${method.name}(${method.parameterTypes.joinToString { it.simpleName }})"
    }
}
