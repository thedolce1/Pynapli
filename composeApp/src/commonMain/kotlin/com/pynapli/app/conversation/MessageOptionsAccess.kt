package com.pynapli.app.conversation

/**
 * True where the platform screen reader already lists a labelled long-click as an action (TalkBack and Switch Access on
 * Android), so the bubble's "Message options" custom action would show twice there. Elsewhere (VoiceOver, desktop and
 * browser screen readers) the custom action is the way in.
 */
internal expect val screenReaderListsLongClick: Boolean
