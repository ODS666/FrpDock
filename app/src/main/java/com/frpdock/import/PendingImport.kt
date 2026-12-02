package com.frpdock.import

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 从外部（分享 / ACTION_SEND）带进来的待导入文本。
 *
 * 用 StateFlow 而不是普通变量：App 已在前台时再次分享走 onNewIntent，普通变量只在
 * 首次组合时被 remember 读一次，第二次分享就静默丢掉。UI 用 collectAsState 订阅。
 */
object PendingImport {
    private val _text = MutableStateFlow<String?>(null)
    val text: StateFlow<String?> = _text

    fun offer(value: String) { _text.value = value }

    /** 读走并清空。 */
    fun take(): String? = _text.value.also { _text.value = null }
}
