package io.github.sandy5544.music

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.fieldAccess
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility
import app.morphe.patcher.patch.SupportedAbi
import app.morphe.patcher.patch.classDefBy
import app.morphe.patcher.util.addMethod
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.packageMetadata
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

private const val APP = "com.google.android.apps.youtube.music"
private const val VERSION = "9.49.53"
private const val BRIDGE = "Lio/github/sandy5544/music/ExternalAudio;"
private const val SESSION = "Landroid/media/session/MediaSession;"
private const val META = "Landroid/media/MediaMetadata;"
private const val STATE = "Landroid/media/session/PlaybackState;"
private const val TRACK = "Landroid/media/AudioTrack;"
private const val BUFFER = "Ljava/nio/ByteBuffer;"

private fun Instruction.call() = (this as? ReferenceInstruction)?.reference as? MethodReference

private fun Method.isBufferHandler() = returnType == "Z" &&
    parameterTypes.map { it.toString() } == listOf(BUFFER, "J", "I") &&
    !AccessFlags.STATIC.isSet(accessFlags)

private fun Instruction.isWrite(): Boolean {
    val ref = call() ?: return false
    return ref.definingClass == TRACK && ref.name == "write" && ref.returnType == "I" &&
        ref.parameterTypes.map { it.toString() } == listOf(BUFFER, "I", "I")
}

// Pinned to the ARM64 build. The interface, buffer contract and raw write must all agree.
private fun findSink(): Pair<MutableMethod, MutableMethod> {
    val sink = mutableClassDefBy("Lbyb;")
    check("Lbxb;" in sink.interfaces && classDefBy("Lbxb;").methods.any {
        it.name == "F" && it.isBufferHandler()
    })
    val handler = sink.methods.single { it.isBufferHandler() }
    val writer = sink.methods.single { m -> m.implementation?.instructions?.any { it.isWrite() } == true }
    check(handler.name == "F" && handler.implementation?.registerCount == 23)
    check(writer.name == "aj" && writer.implementation?.registerCount == 15)
    check(sink.fields.any { it.name == "g" && it.type == "J" && !AccessFlags.STATIC.isSet(it.accessFlags) })
    return handler to writer
}

private fun staticCall(call: Instruction, words: Int, descriptor: String): String {
    require(call.opcode == Opcode.INVOKE_VIRTUAL || call.opcode == Opcode.INVOKE_VIRTUAL_RANGE)
    return when (call) {
        is FiveRegisterInstruction -> {
            require(call.registerCount == words)
            val args = listOf(call.registerC, call.registerD, call.registerE, call.registerF)
                .take(words).joinToString(", ") { "v$it" }
            "invoke-static { $args }, $BRIDGE->$descriptor"
        }
        is RegisterRangeInstruction -> {
            require(call.registerCount == words)
            val end = call.startRegister + words - 1
            "invoke-static/range { v${call.startRegister} .. v$end }, $BRIDGE->$descriptor"
        }
        else -> error("Unexpected invoke layout")
    }
}

private fun observeSession(name: String, type: String, observer: String) {
    val anchor = if (type == META) fieldAccess(opcode = Opcode.IGET_OBJECT, type = META)
        else methodCall(smali = "Landroid/os/RemoteCallbackList;->beginBroadcast()I")
    val site = Fingerprint(filters = listOf(anchor,
        methodCall(definingClass = SESSION, name = name, parameters = listOf(type), returnType = "V")))
    val method = site.method
    val index = site.instructionMatches.last().index
    method.addInstruction(index, staticCall(method.instructions[index], 2, "$observer($SESSION$type)V"))
}

// The platform metadata builder omits MEDIA_ID. Pair it with only the public song fields
// from the player response. Never forward the response object or its streaming data.
private fun observeSong() {
    val model = classDefBy("Lwlh;")
    val getters = mapOf("G" to "Ljava/lang/String;", "F" to "Ljava/lang/String;", "d" to "J", "u" to "Lamjz;")
    check(AccessFlags.INTERFACE.isSet(model.accessFlags) && getters.all { (name, type) ->
        model.methods.any { it.name == name && it.returnType == type && it.parameterTypes.isEmpty() }
    })
    check(classDefBy("Lamjz;").fields.any { it.name == "g" && it.type == "Lamkc;" })
    check(classDefBy("Lamkc;").fields.any { it.name == "p" && it.type == "I" })
    val response = Fingerprint(
        definingClass = "Lacpy;", name = "Q", returnType = "Lacpx;",
        parameters = listOf("Lwlh;", "Ljava/lang/String;"),
        strings = listOf("Null initialPlayabilityStatus"),
        filters = listOf(methodCall(smali = "Lwlh;->G()Ljava/lang/String;"))
    )
    val method = response.method
    check(!AccessFlags.STATIC.isSet(method.accessFlags) && method.implementation?.registerCount == 26)
    response.classDef.addMethod(
        name = "librarySong", accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.STATIC),
        parameters = listOf("Lwlh;"),
        smali = """
            invoke-interface { p0 }, Lwlh;->G()Ljava/lang/String;
            move-result-object v0
            invoke-interface { p0 }, Lwlh;->F()Ljava/lang/String;
            move-result-object v1
            invoke-interface { p0 }, Lwlh;->d()J
            move-result-wide v2
            const/4 v4, 0x0
            invoke-interface { p0 }, Lwlh;->u()Lamjz;
            move-result-object v5
            if-eqz v5, :notify
            iget-object v5, v5, Lamjz;->g:Lamkc;
            if-eqz v5, :notify
            iget v4, v5, Lamkc;->p:I
            :notify
            invoke-static { v0, v1, v2, v3, v4 }, $BRIDGE->onSong(Ljava/lang/String;Ljava/lang/String;JI)V
            return-void
        """
    )
    method.addInstruction(0, "invoke-static/range { p1 .. p1 }, Lacpy;->librarySong(Lwlh;)V")
}

@Suppress("unused")
val libraryAudio = patch(
    name = "Personal library audio",
    description = "Plays matched lossless audio from your own HTTPS library in Song mode. Experimental.",
    default = false
) {
    compatibleWith(Compatibility(
        name = "YouTube Music", packageName = APP,
        targets = listOf(AppTarget(
            version = VERSION, minSdk = 28, isExperimental = true,
            versionCodes = mapOf(SupportedAbi.ARM64_V8A to 94953240)
        ))
    ))
    extendWith("extensions/libraryaudio.mpe")
    execute {
        check(packageMetadata.packageName == APP && packageMetadata.versionName == VERSION &&
            packageMetadata.versionCode == "94953240") {
            "Personal library audio requires the original YouTube Music 9.49.53 ARM64 APK (94953240)."
        }
        val activity = Fingerprint(
            definingClass = "Lcom/google/android/apps/youtube/music/activities/MusicActivity;",
            name = "onCreate", parameters = listOf("Landroid/os/Bundle;"), returnType = "V"
        ).method
        check(!AccessFlags.STATIC.isSet(activity.accessFlags))
        val timeBar = Fingerprint(
            definingClass = "Lcom/google/android/apps/youtube/music/watchpage/MusicPlaybackControlsTimeBar;",
            name = "<init>", parameters = listOf("Landroid/content/Context;", "Landroid/util/AttributeSet;"),
            returnType = "V"
        ).method
        check(timeBar.implementation?.registerCount == 8 && timeBar.instructions.last().opcode == Opcode.RETURN_VOID)
        val (handler, writer) = findSink()
        val index = writer.instructions.indices.single { writer.instructions[it].isWrite() }
        val invoke = staticCall(writer.instructions[index], 4, "write($TRACK${BUFFER}II)I")
        check(writer.instructions.getOrNull(index + 1)?.opcode == Opcode.MOVE_RESULT)

        observeSession("setMetadata", META, "onMetadata")
        observeSession("setPlaybackState", STATE, "onState")
        observeSong()
        // Media3's output stream offset (set by Lbyb.y) changes on gapless transitions.
        mutableClassDefBy("Lbyb;").addMethod(
            name = "libraryTime", accessFlags = listOf(AccessFlags.PRIVATE),
            parameters = listOf(BUFFER, "J"),
            smali = """
                iget-wide v0, p0, Lbyb;->g:J
                invoke-static { p1, p2, p3, v0, v1 }, $BRIDGE->onBuffer(${BUFFER}JJ)V
                return-void
            """
        )
        activity.addInstruction(0, "invoke-static/range { p0 .. p0 }, $BRIDGE->attach(Landroid/app/Activity;)V")
        timeBar.addInstruction(timeBar.instructions.lastIndex,
            "invoke-static/range { p0 .. p0 }, $BRIDGE->bind(Landroid/view/View;)V")
        // Static replacement keeps the original four words, result and exception boundaries.
        writer.replaceInstruction(index, invoke)
        handler.addInstruction(0, "invoke-direct/range { p0 .. p3 }, Lbyb;->libraryTime(${BUFFER}J)V")
    }
}
