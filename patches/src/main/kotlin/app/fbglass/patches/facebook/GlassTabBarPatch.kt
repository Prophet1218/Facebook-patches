@file:Suppress("DEPRECATION")

package app.fbglass.patches.facebook

import app.fbglass.patches.shared.Constants.COMPATIBILITY_FACEBOOK
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodeContext
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod

private const val EXTENSION_CLASS = "Lapp/fbglass/extension/FbGlass;"

/**
 * Facebook's main screen. A manifest component, so its name is never obfuscated (Hushfacebook
 * hooks the same screen).
 */
private const val MAIN_TAB_ACTIVITY = "Lcom/facebook/katana/activity/FbMainTabActivity;"

/** The classes from [type] up through its superclasses. */
private fun BytecodePatchContext.superclassChain(type: String): Sequence<String> = sequence {
    val seen = mutableSetOf<String>()
    var at: String? = type
    var depth = 0
    while (at != null && depth++ < 20 && seen.add(at)) {
        yield(at)
        at = classDefByOrNull(at)?.superclass
    }
}

/**
 * The [name] method that [type] runs, declared in [type] or in the nearest superclass that has it.
 * Android lifecycle methods keep their names, whatever the obfuscator does to the classes.
 */
private fun BytecodePatchContext.declaredInHierarchy(
    type: String,
    name: String,
    vararg parameters: String,
): MutableMethod = superclassChain(type)
    .mapNotNull { mutableClassDefByOrNull(it) }
    .firstNotNullOfOrNull { classDef ->
        classDef.methods.singleOrNull { method ->
            method.name == name && method.returnType == "V" && method.implementation != null &&
                method.parameterTypes.map { it.toString() } == parameters.toList()
        }
    } ?: throw PatchException("No class of $type's hierarchy declares $name")

@Suppress("unused")
val glassTabBarPatch = patch(
    name = "Liquid glass tab bar",
    description = "Replaces the bottom tab bar with the floating liquid glass bar of the Lucent and Iris apps " +
        "(refraction, colour-adapting edge light, spring capsule, magnifying drop on press). " +
        "Use it together with Hushfacebook, with its Rounded tab bar turned off.",
    default = true
) {
    compatibleWith(COMPATIBILITY_FACEBOOK)

    extendWith("extensions/extension.mpe")

    execute {
        // The start of the main screen's onCreate. The extension only watches the screen from
        // here (it touches no view yet), and does nothing on any other screen sharing that method.
        bytecodeContext.declaredInHierarchy(MAIN_TAB_ACTIVITY, "onCreate", "Landroid/os/Bundle;").addInstruction(
            0,
            "invoke-static/range { p0 .. p0 }, $EXTENSION_CLASS->onCreate(Landroid/app/Activity;)V",
        )
    }
}
