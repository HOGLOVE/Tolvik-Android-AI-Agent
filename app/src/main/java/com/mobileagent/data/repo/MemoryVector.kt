package com.mobileagent.data.repo

import com.mobileagent.model.MemoryEntity
import kotlin.math.sqrt

/**
 * 记忆向量的编解码与相似度（纯函数，无网络、无 Android 依赖）。
 *
 * 向量以「逗号分隔的小数文本」存进 [MemoryEntity.embedding]：
 * - 不引本地推理/向量库依赖（BLOB 列类型 + 自定义 TypeConverter 会把 Room 侧搞复杂）；
 * - 单条几千维也只是几 KB 文本量级，记忆库规模小，可接受。
 *
 * 编码格式必须稳定：解码只认「逗号分隔的十进制小数」，任何异常都返回 null（判废），
 * 绝不抛——脏数据来自外部（备份导入、旧版本），不能让检索整条链路挂掉。
 */
internal object MemoryVector {

    /** 编码：null/空向量返回空串（对应「这条没有向量」）。 */
    fun encode(vector: FloatArray?): String {
        if (vector == null || vector.isEmpty()) return ""
        return vector.joinToString(",") { it.toString() }
    }

    /** 解码：空串/脏数据/空元素一律返回 null（判废，退回词面）。 */
    fun decode(raw: String?): FloatArray? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.split(',')
        if (parts.isEmpty()) return null
        val out = FloatArray(parts.size)
        for (i in parts.indices) {
            val token = parts[i].trim()
            if (token.isEmpty()) return null
            val value = token.toFloatOrNull() ?: return null
            if (!value.isFinite()) return null
            out[i] = value
        }
        return out
    }

    /**
     * 余弦相似度；维度不符或零向量返回 null（判废）。
     *
     * 返回值可能为负（反向语义）；是否夹到 [0,1] 由调用方决定——
     * 检索侧用 [coerceIn]，这里保持原始数学值便于单测。
     */
    fun cosine(a: FloatArray, b: FloatArray): Double? {
        if (a.isEmpty() || a.size != b.size) return null
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val x = a[i].toDouble()
            val y = b[i].toDouble()
            if (!x.isFinite() || !y.isFinite()) return null
            dot += x * y
            na += x * x
            nb += y * y
        }
        if (!na.isFinite() || !nb.isFinite() || na <= 0.0 || nb <= 0.0) return null
        val result = dot / (sqrt(na) * sqrt(nb))
        return if (result.isFinite()) result else null
    }

    /**
     * 这条记忆的向量在当前配置下是否可用。
     *
     * 三个硬条件，缺一即判废：
     * 1. 记忆自身带向量（[MemoryEntity.embedding] 非空且能解码）；
     * 2. 声明的维度与实际解码出的长度一致（防脏数据）；
     * 3. 向量模型与当前配置的模型名一致（换模型后语义空间不兼容，旧向量必须作废）。
     */
    fun usableVector(memory: MemoryEntity, currentModel: String?): FloatArray? {
        if (currentModel.isNullOrBlank()) return null
        if (memory.embeddingModel != currentModel) return null
        val vector = decode(memory.embedding) ?: return null
        if (memory.embeddingDim != vector.size) return null
        return vector
    }
}
