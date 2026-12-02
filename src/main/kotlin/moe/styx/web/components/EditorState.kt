package moe.styx.web.components

interface EditorState<T> {
    fun current(): T

    fun replace(newValue: T): T

    fun update(transform: (T) -> T): T = replace(transform(current()))
}

class LocalEditorState<T>(
    initialValue: T,
    private val onChange: (T) -> Unit = {}
) : EditorState<T> {
    private var value: T = initialValue

    override fun current(): T = value

    override fun replace(newValue: T): T {
        value = newValue
        onChange(newValue)
        return newValue
    }
}

private class DelegatingEditorState<T>(
    private val currentProvider: () -> T,
    private val replaceValue: (T) -> T
) : EditorState<T> {
    override fun current(): T = currentProvider()

    override fun replace(newValue: T): T = replaceValue(newValue)
}

fun <T> delegatingEditorState(current: () -> T, replace: (T) -> T): EditorState<T> = DelegatingEditorState(current, replace)
