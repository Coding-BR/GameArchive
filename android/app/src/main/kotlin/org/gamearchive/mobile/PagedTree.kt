package org.gamearchive.mobile

/** Forgejo can report truncated=true even on the final page of a recursive listing. */
class PagedTree {
    companion object { const val MAX_PAGES = 16 }
    private val paths = HashSet<String>()
    private var expected = -1
    var revision: String = ""
        private set
    var complete = false
        private set

    fun accept(sha: String, names: List<String>, total: Int, truncated: Boolean) {
        require(!complete && sha.matches(Regex("[0-9a-fA-F]{40,64}")))
        if (revision.isEmpty()) {
            revision = sha
            expected = total
        }
        require(sha == revision && expected == total) { "A árvore mudou durante a consulta" }
        require(names.all { paths.add(it) }) { "O servidor repetiu caminhos da árvore Git" }
        require(total < 0 || paths.size <= total) { "Total inconsistente na árvore Git" }
        complete = if (total >= 0) paths.size == total else !truncated
    }
}
