package io.github.xxfast.kotlin.native.nuget.winrt

import io.github.composefluent.winrt.runtime.IWinRTObject
import io.github.composefluent.winrt.runtime.RawAddress
import io.github.composefluent.winrt.runtime.WinRTVectorReference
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
 * The same over a self-signed HTTPS listener: Kotlin's filter ignores `Untrusted`, through
 * [ignoreUntrusted].
 */
suspend fun openSelfSigned(url: String, header: String, value: String): Clip =
  Clip(adaptiveSource(url, header, value, trustSelfSigned = true))

/**
 * Issue #623 itself: the awaited `MediaSource` at a `suspend` position (ADR-245 slice 5).
 * Cancelling the C# token cancels the coroutine, and so the WinRT operation it awaits.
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
  if (trustSelfSigned) filter.ignoreUntrusted()
  val client = HttpClient(filter)
  client.defaultRequestHeaders!!.append(header, value)
  return client
}

/**
 * Makes this filter ignore `ChainValidationResult.Untrusted` through the raw `IVector`. The plain
 * `ignorableServerCertificateErrors.add(...)` fails with `E_INVALIDARG` in `kotlin-winrt` 0.1.0: it
 * passes a pointer to a boxed enum where `IVector<ChainValidationResult>.Append` takes the `i4`
 * itself (compose-fluent/kotlin-winrt#31). The list that property returns is backed by a public
 * [WinRTVectorReference], whose [WinRTVectorReference.append] passes one pointer-sized word, and on
 * Win64 an `i4` argument is the low half of that word. Go back to the plain `add` once the
 * `kotlin-winrt` this builds against has #31 fixed.
 */
private fun HttpBaseProtocolFilter.ignoreUntrusted() {
  val errors: IWinRTObject? = ignorableServerCertificateErrors as? IWinRTObject
  val vector: WinRTVectorReference = errors?.nativeObject as? WinRTVectorReference
    ?: error("ignorableServerCertificateErrors is no longer backed by a WinRTVectorReference")

  vector.append(RawAddress(ChainValidationResult.Untrusted.abiValue.toLong()))
}

private suspend fun adaptiveSource(
  url: String,
  header: String,
  value: String,
  trustSelfSigned: Boolean,
): MediaSource {
  val client: HttpClient = client(header, value, trustSelfSigned)
  val result = AdaptiveMediaSource.createFromUriAsync(Uri(url), client).await()
  if (result.status != AdaptiveMediaSourceCreationStatus.Success) {
    throw IllegalStateException(
      "the adaptive source did not open: ${result.status}",
      result.extendedError,
    )
  }

  return MediaSource.createFromAdaptiveMediaSource(result.mediaSource!!)
}
