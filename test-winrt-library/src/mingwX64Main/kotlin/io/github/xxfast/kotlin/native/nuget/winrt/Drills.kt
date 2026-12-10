package io.github.xxfast.kotlin.native.nuget.winrt

import windows.foundation.DeferralCompletedHandler
import windows.graphics.display.DisplayPropertiesEventHandler
import windows.networking.connectivity.NetworkStatusChangedEventHandler
import windows.system.threading.core.SignalHandler
import windows.system.threading.core.SignalNotifier
import windows.ui.popups.IUICommand
import windows.ui.popups.UICommand
import windows.ui.popups.UICommandInvokedHandler

/** A data class whose component is a delegate: the getter, the constructor and `copy`. */
data class Order(val onFed: DeferralCompletedHandler, val count: Int)

/**
 * #635 review rows: the delegate edges a reviewer traced but no row ran. Oreo's drills, each one
 * a path where a handler faults, is disposed, or carries a COM payload.
 */
class Drills {
  var labels: String = ""
    private set

  var defaults: Int = 0
    private set

  /** Review 1: a Kotlin-made handler that throws when C# invokes it. */
  fun broken(): DeferralCompletedHandler = DeferralCompletedHandler { error("Oreo broke the bowl") }

  /**
   * Review 3: Kotlin calls [handler] with a notifier whose native reference it already closed, so
   * C# fails reading the first argument after Kotlin retained both.
   */
  fun signalClosed(name: String, handler: SignalHandler): Boolean {
    val notifier: SignalNotifier = SignalNotifier.attachToEvent(name, SignalHandler { _, _ -> })
    notifier.nativeObject.close()
    return runCatching { handler(notifier, false) }.isFailure
  }

  /** Review 10: the default is a handler of its own, so leaving it out and passing null differ. */
  fun ringOr(
    handler: DeferralCompletedHandler? = DeferralCompletedHandler { defaults++ },
  ): Boolean {
    handler?.invoke()
    return handler != null
  }

  /**
   * Review 11: an interface payload, Kotlin to C#. Kotlin invokes [handler] over a real command.
   */
  fun command(label: String, handler: UICommandInvokedHandler): IUICommand {
    val made: IUICommand = UICommand(label, handler)
    handler(made)
    return made
  }

  /** Review 11: an interface payload, C# to Kotlin. C# invokes this over its own command. */
  fun labeller(): UICommandInvokedHandler =
    UICommandInvokedHandler { command -> labels += command.label }

  /** Review 11: a nullable payload, Kotlin to C#. */
  fun status(handler: NetworkStatusChangedEventHandler, present: Boolean) {
    handler(if (present) this else null)
  }

  /** Review 11: a nullable payload, C# to Kotlin. */
  fun display(): DisplayPropertiesEventHandler =
    DisplayPropertiesEventHandler { sender -> labels += if (sender == null) "none" else "some" }

  fun order(count: Int): Order = Order(DeferralCompletedHandler { defaults += count }, count)
}
