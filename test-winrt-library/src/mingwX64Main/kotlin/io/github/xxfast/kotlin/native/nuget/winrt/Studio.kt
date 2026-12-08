package io.github.xxfast.kotlin.native.nuget.winrt

import io.github.composefluent.winrt.runtime.await
import windows.foundation.Uri
import windows.media.core.MediaSource
import windows.media.streaming.adaptive.AdaptiveMediaSource
import windows.media.streaming.adaptive.AdaptiveMediaSourceCreationStatus
import windows.security.cryptography.certificates.ChainValidationResult
import windows.web.http.HttpClient
import windows.web.http.filters.HttpBaseProtocolFilter

/**
 * Issue #623's snippet. Kotlin builds the WinRT HTTP stack with a default header (the credential
 * lives in Kotlin's `HttpClient`, C# never sees it), awaits the adaptive source and returns a
 * [Clip]. The `suspend` result is a Kotlin class, so this binds on the shipped async route; the
 * WinRT crossing is `Clip.Source`, a slice 4 property.
 */
suspend fun open(url: String, header: String, value: String): Clip =
  Clip(adaptiveSource(url, header, value, trustSelfSigned = false))

/**
 * The same over a self-signed HTTPS listener. Kotlin cannot ignore `Untrusted` today:
 * `ignorableServerCertificateErrors.add` fails with `E_INVALIDARG` in `kotlin-winrt` 0.1.0
 * (compose-fluent/kotlin-winrt#31), so its C# row is a named skip until upstream fixes it.
 */
suspend fun openSelfSigned(url: String, header: String, value: String): Clip =
  Clip(adaptiveSource(url, header, value, trustSelfSigned = true))

/**
 * The awaited `MediaSource` itself at a `suspend` position: ADR-245 slice 5. Declared now so slice
 * 5 only adds tests; until then it must skip with a named diagnostic and never break the build.
 */
suspend fun openSource(url: String, header: String, value: String): MediaSource =
  adaptiveSource(url, header, value, trustSelfSigned = false)

/**
 * A clip whose source Kotlin built, with no network: the Kotlin-built object goes out to C#, comes
 * back in, and Kotlin must see its own instance (`Clip.isOwnSource`).
 */
fun premiere(url: String): Clip = Clip(MediaSource.createFromUri(Uri(url)))

/**
 * The sync half of the snippet: a runtime class Kotlin configures and returns. C# sends through it
 * and the listener sees [header], which C# never set.
 */
fun sessionClient(header: String, value: String): HttpClient = client(header, value, false)

private fun client(header: String, value: String, trustSelfSigned: Boolean): HttpClient {
  val filter = HttpBaseProtocolFilter()
  if (trustSelfSigned) filter.ignorableServerCertificateErrors.add(ChainValidationResult.Untrusted)
  val client = HttpClient(filter)
  client.defaultRequestHeaders!!.append(header, value)
  return client
}

private suspend fun adaptiveSource(
  url: String,
  header: String,
  value: String,
  trustSelfSigned: Boolean,
): MediaSource {
  val client: HttpClient = client(header, value, trustSelfSigned)
  val result = AdaptiveMediaSource.createFromUriAsync(Uri(url), client).await()
  check(result.status == AdaptiveMediaSourceCreationStatus.Success) {
    "the adaptive source did not open: ${result.status}"
  }
  return MediaSource.createFromAdaptiveMediaSource(result.mediaSource!!)
}
