package io.github.xxfast.kotlin.native.nuget.winrt

import windows.foundation.DeferralCompletedHandler
import windows.graphics.SizeInt32
import windows.storage.streams.IBuffer

/** ADR-245 amendment 2026-12-23: an `add`/`remove` pair over a WinRT delegate, on an interface. */
interface Ringing {
  fun addRing(handler: DeferralCompletedHandler)
  fun removeRing(handler: DeferralCompletedHandler)
}

/**
 * Oreo's doorbell: an `add`/`remove` pair over each kind of WinRT type. The lambda pair is one
 * `AddSizeListener` returning an `IDisposable`; the delegate and interface pairs are plain members.
 */
class Doorbell : Ringing {
  private val rings: MutableList<DeferralCompletedHandler> = mutableListOf()
  private val sizes: MutableList<(SizeInt32) -> Unit> = mutableListOf()
  private val bowls: MutableList<IBuffer> = mutableListOf()

  val bowlCount: Int get() = bowls.size

  override fun addRing(handler: DeferralCompletedHandler) {
    rings += handler
  }

  override fun removeRing(handler: DeferralCompletedHandler) {
    rings -= handler
  }

  fun ring() {
    rings.toList().forEach { ring -> ring() }
  }

  fun addSizeListener(listener: (SizeInt32) -> Unit) {
    sizes += listener
  }

  fun removeSizeListener(listener: (SizeInt32) -> Unit) {
    sizes -= listener
  }

  fun resize(width: Int, height: Int) {
    sizes.toList().forEach { listener -> listener(SizeInt32(width, height)) }
  }

  fun addBowl(bowl: IBuffer) {
    bowls += bowl
  }

  fun removeBowl(bowl: IBuffer) {
    bowls -= bowl
  }
}
