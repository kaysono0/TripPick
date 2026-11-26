package app.sweepphoto.analysis

import kotlin.math.min

/**
 * Exact port of the probe's complete-link grouping: cosine dot products, merge only if the minimum
 * cross-group similarity is >= [AnalysisVersions.SIMILARITY_THRESHOLD] (0.60), stable ID ordering.
 * No time/facial hard gates.
 */
object GroupingEngine {

    fun group(
        photoKeys: List<String>,
        embeddings: List<FloatArray>,
        threshold: Float = AnalysisVersions.SIMILARITY_THRESHOLD
    ): List<SimilarGroup> {
        require(photoKeys.size == embeddings.size) { "ID/embedding count mismatch" }
        val count = photoKeys.size
        if (count == 0) return emptyList()
        val dimension = embeddings[0].size
        val scores = Array(count) { FloatArray(count) }
        val groups = ArrayList<MutableList<Int>>(count)
        for (i in 0 until count) {
            groups += mutableListOf(i)
            for (j in 0 until i) {
                var sum = 0f
                val left = embeddings[i]
                val right = embeddings[j]
                for (k in 0 until dimension) sum += left[k] * right[k]
                scores[i][j] = sum
                scores[j][i] = sum
            }
        }
        val order = Comparator<MutableList<Int>> { left, right ->
            for (k in 0 until min(left.size, right.size)) {
                val compare = photoKeys[left[k]].compareTo(photoKeys[right[k]])
                if (compare != 0) return@Comparator compare
            }
            left.size.compareTo(right.size)
        }
        groups.sortWith(order)
        while (true) {
            var bestA = -1
            var bestB = -1
            var best = Float.NEGATIVE_INFINITY
            for (a in 0 until groups.size) {
                for (b in a + 1 until groups.size) {
                    var minimum = Float.POSITIVE_INFINITY
                    for (i in groups[a]) for (j in groups[b]) minimum = min(minimum, scores[i][j])
                    if (minimum >= threshold && minimum > best) {
                        best = minimum
                        bestA = a
                        bestB = b
                    }
                }
            }
            if (bestA < 0) break
            val merged = (groups[bestA] + groups[bestB]).sortedBy { photoKeys[it] }.toMutableList()
            groups.removeAt(bestB)
            groups.removeAt(bestA)
            groups.add(merged)
            groups.sortWith(order)
        }
        return groups.map { indexes ->
            val keys = indexes.map { photoKeys[it] }
            SimilarGroup(groupId = "g:${keys.joinToString(",")}", photoKeys = keys)
        }
    }
}
