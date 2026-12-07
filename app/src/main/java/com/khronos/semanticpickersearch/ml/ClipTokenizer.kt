package com.khronos.semanticpickersearch.ml

import android.content.Context
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale

class ClipTokenizer(context: Context) {

    private val vocab: Map<String, Int>
    private val bpeRanks: Map<Pair<String, String>, Int>
    private val byteEncoder: Map<Int, Char>
    private val cache = HashMap<String, List<Int>>()

    init {
        val jsonStr = context.assets.open("mobileclip/tokenizer.json")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readText() }
        val root = JSONObject(jsonStr)
        val model = root.getJSONObject("model")

        val vocabJson = model.getJSONObject("vocab")
        val vocabMap = HashMap<String, Int>(vocabJson.length())
        val keys = vocabJson.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            vocabMap[k] = vocabJson.getInt(k)
        }
        vocab = vocabMap

        val mergesArr = model.getJSONArray("merges")
        val ranks = HashMap<Pair<String, String>, Int>(mergesArr.length())
        for (i in 0 until mergesArr.length()) {
            val line = mergesArr.getString(i)
            val spaceIdx = line.indexOf(' ')
            if (spaceIdx > 0) {
                val first = line.substring(0, spaceIdx)
                val second = line.substring(spaceIdx + 1)
                ranks[first to second] = i
            }
        }
        bpeRanks = ranks
        byteEncoder = buildBytesToUnicode()
    }

    fun tokenize(text: String): LongArray {
        val cleaned = Normalizer.normalize(text, Normalizer.Form.NFC)
            .replace(WHITESPACE_REGEX, " ")
            .lowercase(Locale.ROOT)
            .trim()

        val tokens = ArrayList<Int>(MAX_LENGTH)
        tokens.add(BOS_TOKEN_ID)

        if (cleaned.isNotEmpty()) {
            val matches = TOKEN_SPLIT_REGEX.findAll(cleaned)
            for (m in matches) {
                val piece = m.value
                val encoded = encodeBytes(piece)
                val bpeTokens = bpe(encoded)
                for (bt in bpeTokens) {
                    if (tokens.size >= MAX_LENGTH - 1) break
                    tokens.add(vocab[bt] ?: EOS_TOKEN_ID)
                }
                if (tokens.size >= MAX_LENGTH - 1) break
            }
        }

        tokens.add(EOS_TOKEN_ID)

        val out = LongArray(MAX_LENGTH) { PAD_TOKEN_ID.toLong() }
        val limit = minOf(tokens.size, MAX_LENGTH)
        for (i in 0 until limit) {
            out[i] = tokens[i].toLong()
        }
        return out
    }

    private fun encodeBytes(word: String): String {
        val bytes = word.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            val unsigned = b.toInt() and 0xFF
            sb.append(byteEncoder[unsigned] ?: '?')
        }
        return sb.toString()
    }

    private fun bpe(token: String): List<String> {
        synchronized(cache) {
            // Check exact string match cache? Cache by string -> BPE subwords would work too
        }
        if (token.isEmpty()) return emptyList()

        val word = ArrayList<String>(token.length)
        for (i in 0 until token.length - 1) {
            word.add(token[i].toString())
        }
        word.add(token.last().toString() + "</w>")

        if (word.size == 1) return word

        var current: List<String> = word
        while (current.size > 1) {
            var minRank = Int.MAX_VALUE
            var bestPair: Pair<String, String>? = null
            for (i in 0 until current.size - 1) {
                val pair = current[i] to current[i + 1]
                val rank = bpeRanks[pair]
                if (rank != null && rank < minRank) {
                    minRank = rank
                    bestPair = pair
                }
            }
            if (bestPair == null) break

            val (first, second) = bestPair
            val merged = ArrayList<String>(current.size)
            var i = 0
            while (i < current.size) {
                if (i < current.size - 1 && current[i] == first && current[i + 1] == second) {
                    merged.add(first + second)
                    i += 2
                } else {
                    merged.add(current[i])
                    i += 1
                }
            }
            current = merged
        }
        return current
    }

    private fun buildBytesToUnicode(): Map<Int, Char> {
        val bs = ArrayList<Int>()
        for (i in '!'.code..'~'.code) bs.add(i)
        for (i in '\u00A1'.code..'\u00AC'.code) bs.add(i)
        for (i in '\u00AE'.code..'\u00FF'.code) bs.add(i)

        val cs = ArrayList<Int>(bs)
        var n = 0
        for (b in 0 until 256) {
            if (b !in bs) {
                bs.add(b)
                cs.add(256 + n)
                n++
            }
        }

        val map = HashMap<Int, Char>(256)
        for (i in bs.indices) {
            map[bs[i]] = cs[i].toChar()
        }
        return map
    }

    companion object {
        const val MAX_LENGTH = 77
        private const val PAD_TOKEN_ID = 0 // "!" in Xenova/mobileclip_s0 tokenizer_config.json
        private const val BOS_TOKEN_ID = 49406
        private const val EOS_TOKEN_ID = 49407
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TOKEN_SPLIT_REGEX =
            Regex("'s|'t|'re|'ve|'m|'ll|'d|[\\p{L}]+|[\\p{N}]|[^\\s\\p{L}\\p{N}]+")
    }
}
