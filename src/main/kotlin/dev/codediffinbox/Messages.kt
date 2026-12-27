package dev.codediffinbox

import java.text.MessageFormat
import java.util.Locale
import java.util.ResourceBundle

private const val BUNDLE = "messages.CodeDiffInboxBundle"

private fun load(locale: Locale): ResourceBundle = ResourceBundle.getBundle(
    BUNDLE, locale, ResourceBundle.Control.getNoFallbackControl(ResourceBundle.Control.FORMAT_PROPERTIES)
)

@Volatile
private var labels = load(Locale.getDefault())

/** Respect the IDE language even when the JVM and OS use a different locale. */
internal fun useLocale(locale: Locale) {
    labels = load(locale)
}

internal fun msg(key: String, vararg arguments: Any): String {
    val resource = labels
    val template = resource.getString(key)
    if (arguments.isEmpty()) return template
    return MessageFormat(template, resource.locale).format(arguments.map { it.toString() }.toTypedArray())
}
