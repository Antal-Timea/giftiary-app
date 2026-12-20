package app.giftiary.testing

import android.content.SharedPreferences

/**
 * [delegate] whose [SharedPreferences.Editor.commit] reports a failed disk write for the edits
 * [fails] picks, by the keys they touch. As on a device, the edit still changes what is read.
 */
class FailingCommitPreferences(private val delegate: SharedPreferences) : SharedPreferences by delegate {

    var fails: (Set<String>) -> Boolean = { false }

    override fun edit(): SharedPreferences.Editor = Editor(delegate.edit())

    private inner class Editor(private val editor: SharedPreferences.Editor) : SharedPreferences.Editor by editor {
        private val keys = mutableSetOf<String>()

        private fun touch(key: String?) = apply { key?.let(keys::add) }

        override fun putString(key: String?, value: String?) = touch(key).also { editor.putString(key, value) }
        override fun putBoolean(key: String?, value: Boolean) = touch(key).also { editor.putBoolean(key, value) }
        override fun remove(key: String?) = touch(key).also { editor.remove(key) }

        override fun commit(): Boolean = editor.commit() && !fails(keys)
    }
}
