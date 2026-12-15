package com.example.crossup.logging

/**
 * Tek bir bellek içi yapılandırılmış JSONL teşhis olayı.
 */
data class StructuredEvent(
    val timestampMs: Long,
    val type: String,
    val traceId: String,
    val matchNo: Int,
    val fields: Map<String, Any?>
)

/**
 * Son yapılandırılmış olayları tutan sabit kapasiteli, iş parçacığı güvenli dairesel tampon.
 */
class EventRingBuffer(private val capacity: Int = 500) {
    private val items = ArrayDeque<StructuredEvent>(capacity.coerceAtLeast(16))

    @Synchronized
    fun add(event: StructuredEvent) {
        if (capacity <= 0) return
        while (items.size >= capacity) {
            items.removeFirst()
        }
        items.addLast(event)
    }

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun clear() {
        items.clear()
    }

    @Synchronized
    fun snapshot(
        matchNo: Int = 0,
        limit: Int = capacity
    ): List<StructuredEvent> {
        val filtered = if (matchNo <= 0) items.toList() else items.filter { it.matchNo == matchNo }
        return if (filtered.size <= limit) filtered else filtered.takeLast(limit.coerceAtLeast(0))
    }
}
