package com.mobileagent.util

import kotlinx.serialization.json.Json

/**
 * 全仓共享的 kotlinx.serialization [Json] 实例。
 *
 * 每次 `Json { ignoreUnknownKeys = true }` 都会新建一份配置好的实例，而 Json 内部带着
 * serializer 查找缓存与（反）序列化器缓存。同一个文件里建一次是必要，三十处各建一次
 * 就是把同一份缓存打散成三十份：包体积上多出三十个匿名对象，运行时每处首次解析都要
 * 重新建表。Json 实例不可变且线程安全，共享没有副作用。
 *
 * 只收**完全相同**的配置组合；带其它选项（prettyPrint、classDiscriminator 等）的
 * 就地保留，不要为了统一而改变输出/解析行为。
 */
object WireJson {

    /** 默认解析：忽略未知字段。读远端 JSON 的最低要求（服务端加字段不该让客户端崩）。 */
    val parsing: Json = Json { ignoreUnknownKeys = true }

    /** 宽松解析：在 [parsing] 之上容忍不规范字面量（未加引号的键、单引号等）。 */
    val tolerant: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    /** 宽松编码：未知字段可忽略，且默认值也写出（用于需要全字段快照的场景）。 */
    val encoding: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** 线上编码：默认值写出、null 字段省略（请求体最小化，如 reasoning_content / tools）。 */
    val wire: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    }
}
