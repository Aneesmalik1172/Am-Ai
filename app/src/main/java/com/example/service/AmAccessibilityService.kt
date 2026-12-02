package com.example.service

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "AmAccessibilityService"

class AmAccessibilityService : AccessibilityService() {

  override fun onServiceConnected() {
    super.onServiceConnected()
    instance = this
    _isConnected.value = true
    Log.d(TAG, "AM AI Accessibility Service connected")
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    val pkg = event.packageName?.toString()
    if (!pkg.isNullOrBlank()) {
      _activePackage.value = pkg
    }
  }

  override fun onInterrupt() {
    Log.w(TAG, "AM AI Accessibility Service interrupted")
  }

  override fun onDestroy() {
    if (instance === this) instance = null
    _isConnected.value = false
    super.onDestroy()
  }

  fun readActiveScreenText(maxNodes: Int = 80): String {
    val root = rootInActiveWindow ?: return ""
    val lines = mutableListOf<String>()
    val seen = HashSet<String>()
    traverseNodes(root) { node ->
      if (lines.size >= maxNodes) return@traverseNodes
      val text = node.text?.toString()?.trim().orEmpty()
      val desc = node.contentDescription?.toString()?.trim().orEmpty()
      val label =
        when {
          text.isNotEmpty() -> text
          desc.isNotEmpty() -> desc
          else -> ""
        }
      if (label.isNotEmpty() && seen.add(label)) {
        val tag = if (node.isClickable) "[Btn] " else if (node.isEditable) "[Input] " else ""
        lines.add("$tag$label")
      }
    }
    return lines.joinToString("\n")
  }

  fun tapByText(targetLabel: String): Boolean {
    val cleanTarget = targetLabel.trim().lowercase()
    if (cleanTarget.isEmpty()) return false
    val root = rootInActiveWindow ?: return false
    var tapped = false

    traverseNodes(root) { node ->
      if (tapped) return@traverseNodes
      val text = node.text?.toString()?.trim()?.lowercase().orEmpty()
      val desc = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
      if (text == cleanTarget || desc == cleanTarget || text.contains(cleanTarget) || desc.contains(cleanTarget)) {
        var clickableNode: AccessibilityNodeInfo? = node
        while (clickableNode != null && !clickableNode.isClickable) {
          clickableNode = clickableNode.parent
        }
        val target = clickableNode ?: node
        if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          tapped = true
        }
      }
    }
    return tapped
  }

  fun typeIntoActiveField(textToType: String, autoTapSend: Boolean = false): Boolean {
    val root = rootInActiveWindow ?: return false
    var targetNode: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
    if (targetNode == null || !targetNode.isEditable) {
      targetNode = null
      traverseNodes(root) { node ->
        if (targetNode == null && node.isEditable && node.isVisibleToUser) {
          targetNode = node
        }
      }
    }
    val editable = targetNode ?: return false
    val args = Bundle().apply {
      putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
    }
    val typed = editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    if (typed && autoTapSend) {
      tapByText("Send")
    }
    return typed
  }

  fun scrollScreen(forward: Boolean): Boolean {
    val root = rootInActiveWindow ?: return false
    var scrolled = false
    traverseNodes(root) { node ->
      if (!scrolled && node.isScrollable) {
        val action =
          if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
          else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        if (node.performAction(action)) {
          scrolled = true
        }
      }
    }
    return scrolled
  }

  fun performBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

  fun performHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

  fun performRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

  fun openNotificationShade(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

  private fun traverseNodes(root: AccessibilityNodeInfo, visitor: (AccessibilityNodeInfo) -> Unit) {
    val queue = ArrayDeque<AccessibilityNodeInfo>()
    queue.add(root)
    var visited = 0
    while (queue.isNotEmpty() && visited < 400) {
      val current = queue.removeFirst()
      visited++
      visitor(current)
      for (i in 0 until current.childCount) {
        current.getChild(i)?.let { queue.add(it) }
      }
    }
  }

  companion object {
    @Volatile
    var instance: AmAccessibilityService? = null
      private set

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _activePackage = MutableStateFlow("")
    val activePackage: StateFlow<String> = _activePackage.asStateFlow()

    fun isEnabledInSettings(context: Context): Boolean {
      if (instance != null) return true
      return try {
        val enabledServices =
          Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
          ) ?: return false
        val expected = ComponentName(context, AmAccessibilityService::class.java).flattenToString()
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
          if (splitter.next().equals(expected, ignoreCase = true)) return true
        }
        false
      } catch (_: Exception) {
        false
      }
    }
  }
}
