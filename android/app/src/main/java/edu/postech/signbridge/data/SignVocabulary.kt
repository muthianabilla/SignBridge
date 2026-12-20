package edu.postech.signbridge.data

import android.content.Context
import edu.postech.signbridge.model.SpokenWordToken
import edu.postech.signbridge.model.VocabularyWord

/**
 * The 20 signs this prototype supports, and the lookups the rest of the app needs.
 *
 * The identifiers must stay exactly as they are and in exactly this order. They are the
 * class labels signbridge_v2.tflite was trained on, listed under "words" in
 * preprocess_config_v2.json, and the model returns a position in that list, not a name.
 * Reordering this list silently maps every prediction to the wrong word.
 *
 * The display labels are the full phrases from labels.json. The app speaks these aloud
 * rather than the bare label, because "potty" on its own is not a sentence a parent hears.
 */
object SignVocabulary {

    /** Folder inside assets/ that holds one short video clip per sign. */
    private const val SIGN_ASSET_FOLDER = "signs"

    val allWords: List<VocabularyWord> = listOf(
        word("hello", "Hello", "hello", "hi", "hey"),
        word("thankyou", "Thank you", "thank you", "thanks", "thankyou"),
        word("please", "Please", "please"),
        word("bye", "Bye", "bye", "goodbye", "bye bye", "see you"),
        word("yes", "Yes", "yes", "yeah", "yep", "okay", "ok"),
        word("no", "No", "no", "nope", "not"),
        word("mom", "Mom", "mom", "mum", "mommy", "mother", "mama"),
        word("dad", "Dad", "dad", "daddy", "father", "papa"),
        word("hungry", "I'm hungry", "hungry", "eat", "food", "snack"),
        word("drink", "I want a drink", "drink", "thirsty", "water", "milk", "juice"),
        word("potty", "I need the toilet", "potty", "toilet", "bathroom", "pee", "restroom"),
        word("owie", "It hurts", "owie", "ouch", "hurt", "hurts", "pain", "sore"),
        word("sick", "I feel sick", "sick", "ill", "unwell", "poorly"),
        word("hot", "It's hot", "hot", "warm", "burning"),
        word("sleep", "I want to sleep", "sleep", "sleepy", "tired", "nap", "bed"),
        word("wait", "Wait", "wait", "hold on", "stop", "pause"),
        word("go", "Let's go", "go", "lets go", "let us go", "leave", "come on"),
        word("finish", "I'm finished", "finish", "finished", "done", "all done", "over"),
        word("mad", "I'm angry", "mad", "angry", "cross", "upset"),
        word("sad", "I'm sad", "sad", "unhappy", "crying", "cry"),
    )

    /** identifier to word, so a model prediction becomes a word in one step. */
    private val wordsByIdentifier: Map<String, VocabularyWord> =
        allWords.associateBy { vocabularyWord -> vocabularyWord.identifier }

    /**
     * Every spoken alias to its word. Built once, because tokenizing runs on every
     * partial transcript Vosk emits, which is several times a second while a parent talks.
     */
    private val wordsBySpokenAlias: Map<String, VocabularyWord> = buildMap {
        for (vocabularyWord in allWords) {
            for (alias in vocabularyWord.spokenAliases) {
                put(alias, vocabularyWord)
            }
        }
    }

    /** Longest alias measured in words, so matching knows how far ahead to look. */
    private val longestAliasWordCount: Int = wordsBySpokenAlias.keys
        .maxOf { alias -> alias.split(' ').size }

    /**
     * Asset file names found under assets/signs/, read once on first use.
     *
     * A sign with no clip is not an error. The app still speaks the word and marks the
     * tile as having no video, which is how a half-filled video set stays usable.
     */
    @Volatile
    private var cachedSignAssetNames: Set<String>? = null

    /**
     * Looks up a word by the identifier the sign recognizer returned.
     *
     * Takes a nullable identifier, because a frame with no confident prediction carries none.
     */
    fun findWord(identifier: String?): VocabularyWord? {
        if (identifier == null) return null
        return wordsByIdentifier[identifier.trim().lowercase()]
    }

    /** True when assets/signs/ holds this word's clip. */
    fun hasVideoAsset(applicationContext: Context, vocabularyWord: VocabularyWord): Boolean {
        return signAssetNames(applicationContext).contains(vocabularyWord.videoFileName)
    }

    /**
     * The clip's address for Media3. The asset:// scheme lets ExoPlayer read straight out
     * of the APK, so the videos never have to be unpacked to storage.
     */
    fun assetUriForWord(vocabularyWord: VocabularyWord): String {
        return "asset:///$SIGN_ASSET_FOLDER/${vocabularyWord.videoFileName}"
    }

    /**
     * Splits a spoken sentence into signs to play and words to skip.
     *
     * Longer aliases win, so "thank you" becomes one sign instead of "thank" plus an
     * unsupported "you". Words outside the vocabulary are kept as UnsupportedWord rather
     * than dropped, so the parent can see which part of their sentence went nowhere.
     */
    fun tokenizeSentence(sentence: String, applicationContext: Context): List<SpokenWordToken> {
        val spokenWords = sentence
            .lowercase()
            .split(Regex("[^a-z']+"))
            .filter { candidate -> candidate.isNotBlank() }

        val tokens = mutableListOf<SpokenWordToken>()
        var index = 0

        while (index < spokenWords.size) {
            var matchedWord: VocabularyWord? = null
            var matchedLength = 0

            val longestPossible = minOf(longestAliasWordCount, spokenWords.size - index)
            for (length in longestPossible downTo 1) {
                val phrase = spokenWords.subList(index, index + length).joinToString(" ")
                val candidate = wordsBySpokenAlias[phrase]
                if (candidate != null) {
                    matchedWord = candidate
                    matchedLength = length
                    break
                }
            }

            if (matchedWord != null) {
                tokens += SpokenWordToken.MatchedSign(
                    spokenText = spokenWords.subList(index, index + matchedLength)
                        .joinToString(" "),
                    vocabularyWord = matchedWord,
                    isVideoAssetAvailable = hasVideoAsset(applicationContext, matchedWord),
                )
                index += matchedLength
            } else {
                tokens += SpokenWordToken.UnsupportedWord(spokenText = spokenWords[index])
                index += 1
            }
        }

        return tokens
    }

    private fun signAssetNames(applicationContext: Context): Set<String> {
        cachedSignAssetNames?.let { cached -> return cached }
        // A missing signs/ folder throws rather than returning empty, so catch it here and
        // let the app run with no clips instead of crashing on the first spoken word.
        val names = runCatching {
            applicationContext.assets.list(SIGN_ASSET_FOLDER)?.toSet() ?: emptySet()
        }.getOrDefault(emptySet())
        cachedSignAssetNames = names
        return names
    }

    private fun word(
        identifier: String,
        displayLabel: String,
        vararg spokenAliases: String,
    ): VocabularyWord = VocabularyWord(
        identifier = identifier,
        displayLabel = displayLabel,
        videoFileName = "$identifier.mp4",
        spokenAliases = spokenAliases.toList(),
    )
}
