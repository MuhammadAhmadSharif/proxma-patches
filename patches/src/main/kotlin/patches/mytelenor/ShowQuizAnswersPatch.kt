package patches.mytelenor

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Field
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import org.w3c.dom.Element

/*
 * Show the Answer & Win / Test Your Skills answer key in a notification, for logged-in users AND guests.
 *
 * The questions response already carries `isCorrect` on every choice (the app uses it to colour the
 * right option after a tap). Instead of touching the network stack (OkHttp/Retrofit are R8-obfuscated,
 * so a runtime hook by class name finds nothing), this patch hooks the app's own quiz models:
 *
 *   - the response data class   (has a "triviaQuestions" key)  -> QuizHelper.onQuestions(this)
 *   - each question class       (has a "choices" key)          -> QuizHelper.onQuestion(this)
 *   - each choice class         (has an "isCorrect" key)       -> QuizHelper.onChoice(this)
 *
 * Matching is package- and annotation-agnostic so R8 repackaging (classes moved outside
 * com/telenor/pakistan/mytelenor/, or @SerializedName renamed/replaced by @Json / @SerialName)
 * still resolves across app updates (e.g. 4.2.63 -> 4.2.64).
 */

private const val QUIZ_HELPER = "Lapp/proxma/mytelenor/QuizHelper;"
private const val APP_PREFIX = "Lcom/telenor/pakistan/mytelenor/"

private val IGNORED_CLASS_PREFIXES = listOf(
    "Ljava/",
    "Ljavax/",
    "Landroid/",
    "Landroidx/",
    "Lkotlin/",
    "Lkotlinx/",
    "Lcom/google/",
    "Lcom/facebook/",
    "Lcom/tiktok/",
    "Lcom/mixpanel/",
    "Lcom/useinsider/",
    "Lcom/amazonaws/",
    "Lokhttp3/",
    "Lokio/",
    "Lretrofit2/",
    "Lio/",
    "Lorg/",
    "Lapp/proxma/",
)

private val IGNORED_ANNOTATION_PREFIXES = listOf(
    "Ldalvik/",
    "Ljava/",
    "Ljavax/",
    "Landroid/",
    "Landroidx/",
    "Lkotlin/",
)

private val STRONG_CORRECT_KEYS = setOf("iscorrect", "is_correct", "isright", "isanswer")
private val CHOICE_HINT_KEYS = setOf(
    "choiceid", "choice_id", "choice", "choicetext", "choice_text",
    "option", "optiontext", "option_text", "answer", "answertext", "answer_text",
)
private val QUESTION_HINT_KEYS = setOf(
    "questionid", "question_id", "question", "questiontext", "question_text",
    "triviaid", "trivia_id", "triviaquestion",
)
private val DATA_KEYS = setOf("triviaquestions", "trivia_questions", "quizquestions", "quiz_questions")

private fun isIgnoredClass(type: String): Boolean =
    IGNORED_CLASS_PREFIXES.any { type.startsWith(it) }

/** All candidate JSON keys for this field: any string value in any non-framework annotation, plus field name. */
private fun Field.jsonKeys(): Set<String> {
    val keys = linkedSetOf(name.lowercase())
    for (annotation in annotations) {
        if (IGNORED_ANNOTATION_PREFIXES.any { annotation.type.startsWith(it) }) continue
        for (element in annotation.elements) {
            val str = (element.value as? StringEncodedValue)?.value
            if (!str.isNullOrEmpty()) keys += str.lowercase()
        }
    }
    return keys
}

private fun ClassDef.allJsonKeys(): Set<String> {
    val out = hashSetOf<String>()
    for (f in fields) out += f.jsonKeys()
    return out
}

private fun ClassDef.referencesString(target: String): Boolean =
    methods.any { method ->
        method.implementation?.instructions?.any { insn ->
            ((insn as? ReferenceInstruction)?.reference as? StringReference)
                ?.string
                ?.equals(target, ignoreCase = true) == true
        } == true
    }

private val quizNotificationPermissionPatch = resourcePatch {
    finalize {
        document("AndroidManifest.xml").use { doc ->
            val manifest = doc.documentElement
            val permissions = doc.getElementsByTagName("uses-permission")
            val permission = "android.permission.POST_NOTIFICATIONS"
            if ((0 until permissions.length).none {
                    (permissions.item(it) as Element).getAttribute("android:name") == permission
                }
            ) {
                manifest.insertBefore(
                    doc.createElement("uses-permission").apply { setAttribute("android:name", permission) },
                    manifest.firstChild,
                )
            }
        }
    }
}

@Suppress("unused")
val showQuizAnswersPatch = bytecodePatch(
    name = "Show quiz answers",
    description = "Shows the Answer & Win / Test Your Skills compact answer key (e.g. 21323) and numbered " +
        "correct answers in a notification as soon as the quiz opens, without modifying the option buttons. " +
        "Works for logged-in users and in guest mode. Nothing is answered or submitted for you.",
) {
    compatibleWith(COMPATIBILITY_MYTELENOR)
    extendWith("extensions/extension.mpe")
    dependsOn(quizNotificationPermissionPatch)

    execute {
        val allCandidates = mutableMapOf<String, ClassDef>()
        val dataClasses = mutableListOf<ClassDef>()
        val questionClasses = mutableListOf<ClassDef>()
        val choiceClasses = mutableListOf<ClassDef>()

        // Collect first: mutating classes while the patcher walks the class list is not safe.
        classDefForEach { classDef ->
            if (isIgnoredClass(classDef.type)) return@classDefForEach
            if (AccessFlags.INTERFACE.isSet(classDef.accessFlags)) return@classDefForEach
            allCandidates[classDef.type] = classDef

            val keys = classDef.allJsonKeys()
            val isChoice = keys.any { it in STRONG_CORRECT_KEYS } ||
                ("correct" in keys && keys.any { it in CHOICE_HINT_KEYS })
            val isQuestion = "choices" in keys &&
                (classDef.type.startsWith(APP_PREFIX) || keys.any { it in QUESTION_HINT_KEYS })
            val isData = keys.any { it in DATA_KEYS }

            when {
                isChoice -> choiceClasses += classDef
                isQuestion -> questionClasses += classDef
                isData -> dataClasses += classDef
            }
        }

        // Fallback 1: Kotlinx-serialization $$serializer or getter-named isCorrect() models.
        if (choiceClasses.isEmpty()) {
            for (classDef in allCandidates.values) {
                if (classDef.type.endsWith("\$\$serializer;") && classDef.referencesString("isCorrect")) {
                    val modelType = classDef.type.removeSuffix("\$\$serializer;") + ";"
                    allCandidates[modelType]?.let { choiceClasses += it }
                } else {
                    val hasCorrectGetter = classDef.methods.any {
                        it.parameterTypes.isEmpty() &&
                            (it.name.equals("isCorrect", ignoreCase = true) ||
                                it.name.equals("getIsCorrect", ignoreCase = true))
                    }
                    if (hasCorrectGetter && classDef.allJsonKeys().any { it in CHOICE_HINT_KEYS }) {
                        choiceClasses += classDef
                    }
                }
            }
        }

        if (choiceClasses.isEmpty()) {
            // Gather concise diagnostics so any schema/obfuscation change in a new APK version is immediately visible.
            val quizNamed = allCandidates.keys
                .filter {
                    it.contains("AnswerAndWin", ignoreCase = true) ||
                        it.contains("Trivia", ignoreCase = true) ||
                        it.contains("Quiz", ignoreCase = true)
                }
                .take(8)
            val strHolders = allCandidates.values
                .filter {
                    it.referencesString("isCorrect") ||
                        it.referencesString("triviaQuestions") ||
                        it.referencesString("qplayandwin")
                }
                .map { it.type }
                .take(8)
            val qTypes = questionClasses.map { it.type }.take(4)
            val dTypes = dataClasses.map { it.type }.take(4)
            throw PatchException(
                "Show quiz answers: no quiz choice model (field \"isCorrect\") found in this My Telenor build. " +
                    "Diag: data=$dTypes, questions=$qTypes, quizClasses=$quizNamed, strHolders=$strHolders",
            )
        }

        fun hookGetters(classDef: ClassDef, callback: String, acceptReturnType: (String) -> Boolean): Int {
            var hooked = 0
            mutableClassDefBy(classDef).methods
                .filter { method ->
                    method.implementation != null &&
                        !AccessFlags.STATIC.isSet(method.accessFlags) &&
                        !AccessFlags.ABSTRACT.isSet(method.accessFlags) &&
                        method.parameterTypes.isEmpty() &&
                        method.name != "<init>" &&
                        method.name != "<clinit>" &&
                        method.name != "toString" &&
                        method.name != "hashCode" &&
                        acceptReturnType(method.returnType)
                }
                .forEach { method ->
                    method.addInstructions(
                        0,
                        "invoke-static/range {p0 .. p0}, $QUIZ_HELPER->$callback(Ljava/lang/Object;)V",
                    )
                    hooked++
                }
            return hooked
        }

        var hooked = 0
        dataClasses.forEach { hooked += hookGetters(it, "onQuestions") { type -> type != "V" } }
        questionClasses.forEach { hooked += hookGetters(it, "onQuestion") { type -> type != "V" } }
        choiceClasses.forEach { hooked += hookGetters(it, "onChoice") { type -> type != "V" } }

        if (hooked == 0) {
            throw PatchException(
                "Show quiz answers: found quiz models (choices=${choiceClasses.map { it.type }}) " +
                    "but none of their getters could be hooked",
            )
        }

        // Startup hook: confirms the patch is installed (one toast) and asks for notification permission
        // on Android 13+, so the answers notification can actually be shown.
        mytelenorMainActivityOnCreateFingerprint.method.addInstructions(
            0,
            "invoke-static/range {p0 .. p0}, $QUIZ_HELPER->onAppStart(Landroid/app/Activity;)V",
        )
    }
}
