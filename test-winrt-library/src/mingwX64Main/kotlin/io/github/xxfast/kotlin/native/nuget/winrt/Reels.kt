package io.github.xxfast.kotlin.native.nuget.winrt

import windows.media.core.MediaSource

/** A runtime-class receiver: a C# extension method on `Windows.Media.Core.MediaSource`. */
fun MediaSource.describe(): String = if (isOpen) "open reel" else "closed reel"
