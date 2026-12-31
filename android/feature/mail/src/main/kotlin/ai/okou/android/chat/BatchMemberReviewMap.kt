package ai.okou.android.chat

import ai.okou.android.chat.MailDraftModel.BatchMemberReview

private const val BitsPerLevel = 4
private const val LevelMask = (1 shl BitsPerLevel) - 1
private const val MaxStackDepth = 10

/**
 * Immutable bitmap-indexed persistent hash trie mapping canonical draft IDs to streamed batch
 * member reviews. Each [put] copies only the nodes on the updated key's path (`O(log_16 N)`),
 * returns `this` for unchanged entries, and shares unmodified subtrees so [equals] can skip them
 * via reference equality.
 */
internal class BatchMemberReviewMap private constructor(private val root: Node?) :
    AbstractMap<String, BatchMemberReview>() {

    override val size: Int
        get() = root?.size ?: 0

    override val entries: Set<Map.Entry<String, BatchMemberReview>>
        get() = EntrySet(this)

    override fun get(key: String): BatchMemberReview? = findLeaf(key)?.value

    override fun containsKey(key: String): Boolean = findLeaf(key) != null

    fun put(key: String, value: BatchMemberReview): BatchMemberReviewMap {
        val hash = key.hashCode()
        val current = root ?: return BatchMemberReviewMap(Leaf(hash, key, value))
        val next = putNode(current, hash, key, value, shift = 0)
        return if (next === current) this else BatchMemberReviewMap(next)
    }

    /** Compare observed snapshots, even when the collector skipped several puts or a reset. */
    fun forEachChangeFrom(
        previous: BatchMemberReviewMap,
        visit: (String, BatchMemberReview?, BatchMemberReview?) -> Unit,
    ) {
        previous.root?.forEachUnshared(root) { old ->
            val current = get(old.key)
            if (old.value != current) visit(old.key, old.value, current)
        }
        root?.forEachUnshared(previous.root) { current ->
            if (current.key !in previous) visit(current.key, null, current.value)
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Map<*, *>) return false
        if (size != other.size) return false
        if (other is BatchMemberReviewMap) return nodesEqual(root, other.root)
        return super.equals(other)
    }

    private fun findLeaf(key: String): Leaf? {
        var node = root ?: return null
        val hash = key.hashCode()
        var shift = 0
        while (true) {
            when (node) {
                is Leaf -> return if (node.hash == hash && node.key == key) node else null
                is Collision -> {
                    if (node.hash != hash) return null
                    for (leaf in node.leaves) {
                        if (leaf.key == key) return leaf
                    }
                    return null
                }
                is Branch -> {
                    val bit = 1 shl ((hash ushr shift) and LevelMask)
                    node = node.child(bit) ?: return null
                    shift += BitsPerLevel
                }
            }
        }
    }

    private sealed interface Node {
        val size: Int
    }

    private class Leaf(
        val hash: Int,
        override val key: String,
        override val value: BatchMemberReview,
    ) : Node, Map.Entry<String, BatchMemberReview> {
        override val size: Int
            get() = 1

        override fun equals(other: Any?): Boolean =
            other is Map.Entry<*, *> && key == other.key && value == other.value

        override fun hashCode(): Int = key.hashCode() xor value.hashCode()

        override fun toString(): String = "$key=$value"
    }

    private class Collision(val hash: Int, val leaves: Array<Leaf>) : Node {
        override val size: Int
            get() = leaves.size
    }

    private class Branch(val bitmap: Int, val children: Array<Node>, override val size: Int) :
        Node {
        fun child(bit: Int): Node? =
            if (bitmap and bit == 0) null else children[Integer.bitCount(bitmap and (bit - 1))]
    }

    // An insertion can split a leaf or shift child indices. Match branches by hash slot and
    // let the caller compare keys at the frontier, including full-hash collisions.
    private fun Node.forEachUnshared(other: Node?, visit: (Leaf) -> Unit) {
        if (this === other) return
        when (this) {
            is Leaf -> visit(this)
            is Collision -> leaves.forEach(visit)
            is Branch -> {
                var slots = bitmap
                for (child in children) {
                    val bit = Integer.lowestOneBit(slots)
                    child.forEachUnshared((other as? Branch)?.child(bit), visit)
                    slots = slots xor bit
                }
            }
        }
    }

    private class EntrySet(private val map: BatchMemberReviewMap) :
        AbstractSet<Map.Entry<String, BatchMemberReview>>() {
        override val size: Int
            get() = map.size

        override fun contains(element: Map.Entry<String, BatchMemberReview>): Boolean {
            val leaf = map.findLeaf(element.key) ?: return false
            return leaf.value == element.value
        }

        override fun iterator(): Iterator<Map.Entry<String, BatchMemberReview>> =
            NodeIterator(map.root)
    }

    private class NodeIterator(root: Node?) : Iterator<Map.Entry<String, BatchMemberReview>> {
        private val stack = arrayOfNulls<Node>(MaxStackDepth)
        private val indices = IntArray(MaxStackDepth)
        private var depth = 0
        private var nextLeaf: Leaf? = null

        init {
            if (root != null) {
                push(root)
                advance()
            }
        }

        override fun hasNext(): Boolean = nextLeaf != null

        override fun next(): Map.Entry<String, BatchMemberReview> {
            val current = nextLeaf ?: throw NoSuchElementException()
            advance()
            return current
        }

        private fun push(node: Node) {
            stack[depth] = node
            indices[depth] = 0
            depth++
        }

        private fun advance() {
            nextLeaf = null
            while (depth > 0) {
                val topIndex = depth - 1
                when (val node = checkNotNull(stack[topIndex])) {
                    is Leaf -> {
                        stack[topIndex] = null
                        depth--
                        nextLeaf = node
                        return
                    }
                    is Collision -> {
                        val idx = indices[topIndex]
                        if (idx < node.leaves.size) {
                            indices[topIndex] = idx + 1
                            nextLeaf = node.leaves[idx]
                            return
                        }
                        stack[topIndex] = null
                        depth--
                    }
                    is Branch -> {
                        val idx = indices[topIndex]
                        if (idx < node.children.size) {
                            indices[topIndex] = idx + 1
                            push(node.children[idx])
                        } else {
                            stack[topIndex] = null
                            depth--
                        }
                    }
                }
            }
        }
    }

    companion object {
        private val Empty = BatchMemberReviewMap(null)

        fun empty(): BatchMemberReviewMap = Empty

        private fun putNode(
            node: Node,
            hash: Int,
            key: String,
            value: BatchMemberReview,
            shift: Int,
        ): Node =
            when (node) {
                is Leaf -> {
                    if (node.hash == hash) {
                        if (node.key == key) {
                            if (node.value == value) node else Leaf(hash, key, value)
                        } else {
                            Collision(hash, arrayOf(node, Leaf(hash, key, value)))
                        }
                    } else {
                        splitNodes(node, node.hash, Leaf(hash, key, value), hash, shift)
                    }
                }
                is Collision -> {
                    if (node.hash == hash) {
                        val leaves = node.leaves
                        var matchIndex = -1
                        for (i in leaves.indices) {
                            if (leaves[i].key == key) {
                                matchIndex = i
                                break
                            }
                        }
                        if (matchIndex >= 0) {
                            if (leaves[matchIndex].value == value) {
                                node
                            } else {
                                val nextLeaves = leaves.copyOf()
                                nextLeaves[matchIndex] = Leaf(hash, key, value)
                                Collision(hash, nextLeaves)
                            }
                        } else {
                            val inserted = Leaf(hash, key, value)
                            val nextLeaves =
                                Array(leaves.size + 1) { i ->
                                    if (i < leaves.size) leaves[i] else inserted
                                }
                            Collision(hash, nextLeaves)
                        }
                    } else {
                        splitNodes(node, node.hash, Leaf(hash, key, value), hash, shift)
                    }
                }
                is Branch -> {
                    val bit = 1 shl ((hash ushr shift) and LevelMask)
                    val index = Integer.bitCount(node.bitmap and (bit - 1))
                    if ((node.bitmap and bit) != 0) {
                        val existing = node.children[index]
                        val updated = putNode(existing, hash, key, value, shift + BitsPerLevel)
                        if (updated === existing) {
                            node
                        } else {
                            val nextChildren = node.children.copyOf()
                            nextChildren[index] = updated
                            Branch(
                                node.bitmap,
                                nextChildren,
                                node.size + (updated.size - existing.size),
                            )
                        }
                    } else {
                        val oldChildren = node.children
                        val inserted = Leaf(hash, key, value)
                        val nextChildren =
                            Array(oldChildren.size + 1) { i ->
                                when {
                                    i < index -> oldChildren[i]
                                    i == index -> inserted
                                    else -> oldChildren[i - 1]
                                }
                            }
                        Branch(node.bitmap or bit, nextChildren, node.size + 1)
                    }
                }
            }

        private fun splitNodes(
            existing: Node,
            existingHash: Int,
            inserted: Leaf,
            insertedHash: Int,
            shift: Int,
        ): Branch {
            val existingNibble = (existingHash ushr shift) and LevelMask
            val insertedNibble = (insertedHash ushr shift) and LevelMask
            val totalSize = existing.size + 1
            if (existingNibble == insertedNibble) {
                val child =
                    splitNodes(existing, existingHash, inserted, insertedHash, shift + BitsPerLevel)
                return Branch(1 shl existingNibble, arrayOf(child), totalSize)
            }
            val existingBit = 1 shl existingNibble
            val insertedBit = 1 shl insertedNibble
            val children =
                if (existingNibble < insertedNibble) arrayOf(existing, inserted)
                else arrayOf(inserted, existing)
            return Branch(existingBit or insertedBit, children, totalSize)
        }

        private fun nodesEqual(a: Node?, b: Node?): Boolean {
            if (a === b) return true
            if (a == null || b == null || a.size != b.size) return false
            return when {
                a is Leaf && b is Leaf -> a.hash == b.hash && a.key == b.key && a.value == b.value
                a is Branch && b is Branch -> {
                    if (a.bitmap != b.bitmap) return false
                    val ac = a.children
                    val bc = b.children
                    for (i in ac.indices) {
                        if (!nodesEqual(ac[i], bc[i])) return false
                    }
                    true
                }
                a is Collision && b is Collision -> {
                    if (a.hash != b.hash) return false
                    a.leaves.all { al ->
                        b.leaves.any { bl -> al.key == bl.key && al.value == bl.value }
                    }
                }
                else -> false
            }
        }
    }
}
