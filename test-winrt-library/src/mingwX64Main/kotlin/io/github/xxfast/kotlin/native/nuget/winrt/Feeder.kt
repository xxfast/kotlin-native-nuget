@file:OptIn(ExperimentalNativeApi::class)

package io.github.xxfast.kotlin.native.nuget.winrt

import windows.devices.perception.provider.PerceptionFaceAuthenticationGroup
import windows.devices.perception.provider.PerceptionStartFaceAuthenticationHandler
import windows.devices.perception.provider.PerceptionStopFaceAuthenticationHandler
import windows.foundation.Deferral
import windows.foundation.DeferralCompletedHandler
import windows.system.threading.ThreadPoolTimer
import windows.system.threading.TimerElapsedHandler
import windows.system.threading.WorkItemHandler
import windows.system.threading.core.SignalHandler
import windows.system.threading.core.SignalNotifier
import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference
import kotlin.time.Duration.Companion.milliseconds

/** How much Oreo gets; a plain Kotlin enum, the sibling argument a throw-path row breaks. */
enum class Portion { Snack, Meal }

/**
 * ADR-245 slice 9 (decision 10): a `kotlin-winrt` delegate (a `fun interface`) crosses as the
 * CsWinRT delegate at a parameter, a return and a property. Oreo's timed feeder: C# hands it the
 * handler WinRT rings, and it hands C# the handlers Kotlin made.
 *
 * A C# delegate Kotlin (or WinRT) keeps lives until that side drops it; a Kotlin delegate C# keeps
 * lives until C# collects its delegate. Nothing is disposed by hand.
 */
class Feeder(private val onServed: DeferralCompletedHandler?) {
  private var timer: ThreadPoolTimer? = null

  /** A nullable delegate property Kotlin keeps after the setter returned. */
  var onElapsed: TimerElapsedHandler? = null

  /** A non-null delegate property, Kotlin-made until C# replaces it. */
  var onRefill: DeferralCompletedHandler = DeferralCompletedHandler { refills++ }

  var refills: Int = 0
    private set

  var ticks: Int = 0
    private set

  /** WinRT keeps [handler] until the one-shot timer fired; Kotlin keeps nothing. */
  fun schedule(handler: TimerElapsedHandler, delayMillis: Int) {
    ThreadPoolTimer.createTimer(handler, delayMillis.milliseconds)
  }

  /** WinRT keeps [handler] for as long as the periodic timer runs, until [stop]. */
  fun repeat(handler: TimerElapsedHandler, periodMillis: Int) {
    timer = ThreadPoolTimer.createPeriodicTimer(handler, periodMillis.milliseconds)
  }

  fun stop() {
    timer?.cancel()
    timer = null
  }

  /** The kept property handler, given to WinRT after the setter returned. */
  fun scheduleKept(delayMillis: Int): Boolean {
    val handler: TimerElapsedHandler = onElapsed ?: return false
    ThreadPoolTimer.createTimer(handler, delayMillis.milliseconds)
    return true
  }

  /** The constructor's handler, invoked long after the constructor returned. */
  fun serve(): Boolean {
    val handler: DeferralCompletedHandler = onServed ?: return false
    handler()
    return true
  }

  fun refill() {
    onRefill()
  }

  /** A Kotlin-made handler C# gives to its own `ThreadPoolTimer`. */
  fun counter(): TimerElapsedHandler = TimerElapsedHandler { ticks++ }

  /** A Kotlin-made arity 0 handler C# invokes itself. */
  fun bowl(): DeferralCompletedHandler = DeferralCompletedHandler { refills++ }

  fun maybeBowl(present: Boolean): DeferralCompletedHandler? = if (present) bowl() else null

  fun isPresent(handler: DeferralCompletedHandler?): Boolean = handler != null

  /** A `Result` of a delegate: C# gets the delegate, or the failure as its exception. */
  fun tryBowl(present: Boolean): Result<DeferralCompletedHandler> =
    if (present) Result.success(bowl()) else Result.failure(IllegalStateException("no bowl"))

  /** A defaulted nullable delegate: C# may leave it out. */
  fun ringOr(handler: DeferralCompletedHandler? = null): Boolean {
    handler?.invoke()
    return handler != null
  }

  /**
   * Arity 2, a runtime class and a `Boolean`: WinRT rings [handler] when the named event C# made
   * is set, or after [timeoutMillis].
   */
  fun attach(name: String, handler: SignalHandler, timeoutMillis: Int): SignalNotifier {
    val notifier: SignalNotifier =
      SignalNotifier.attachToEvent(name, handler, timeoutMillis.milliseconds)
    notifier.enable()
    return notifier
  }

  /**
   * A delegate with a result, over SDK types CsWinRT marks `[Obsolete]`: Kotlin invokes [start]
   * over a real group and returns its answer.
   */
  fun authenticate(
    start: PerceptionStartFaceAuthenticationHandler,
    stop: PerceptionStopFaceAuthenticationHandler,
  ): Boolean = start(PerceptionFaceAuthenticationGroup(listOf("oreo"), start, stop))

  /** A Kotlin-made delegate with a result, which C# invokes. */
  fun gate(open: Boolean): PerceptionStartFaceAuthenticationHandler =
    PerceptionStartFaceAuthenticationHandler { open }

  /** A real WinRT object that keeps [handler] until C# completes it. */
  fun deferral(handler: DeferralCompletedHandler): Deferral = Deferral(handler)

  /** Throw path: [portion] is read after [handler] was taken, and an unknown one throws. */
  fun scheduleFor(handler: TimerElapsedHandler, portion: Portion): String {
    ThreadPoolTimer.createTimer(handler, 1.milliseconds)
    return portion.name
  }

  /** Throw path: C# refuses a null [label] after it minted [handler]'s Kotlin function. */
  fun scheduleNamed(handler: TimerElapsedHandler, label: String): String = label

  /** Throw path: the member itself throws, [handler] taken and never kept. */
  fun jam(handler: DeferralCompletedHandler): Boolean = error("Oreo jammed the feeder")

  /** Skipped, `WINRT_UNSUPPORTED_SHAPE`: its `WinRTAsyncActionReference` parameter has no crossing. */
  fun work(handler: WorkItemHandler): Boolean = true

  /** Skipped, `WINRT_UNSUPPORTED_SHAPE`: a delegate crosses at no collection position. */
  fun queue(handlers: List<DeferralCompletedHandler>): Int = handlers.size

  /** Skipped, `WINRT_UNSUPPORTED_SHAPE`: a delegate crosses at no `suspend` member. */
  suspend fun serveLater(handler: DeferralCompletedHandler) {
    handler()
  }
}

/** An `object` owner: a property C# sets and reads, and a member that invokes it. */
object Kitchen {
  var onDinner: DeferralCompletedHandler? = null

  fun ring(): Boolean {
    val handler: DeferralCompletedHandler = onDinner ?: return false
    handler()
    return true
  }
}

/** An extension function over a plain Kotlin class. */
fun Feeder.serveWith(handler: DeferralCompletedHandler) {
  handler()
}

/**
 * The leak harness's view of a Kotlin-made delegate (`WinRTLeakTests`): Kotlin watches its own
 * handler through a weak reference, so C# can ask whether its delegate still keeps it alive.
 */
object Pager {
  private var watched: WeakReference<DeferralCompletedHandler>? = null

  var pages: Int = 0
    private set

  /**
   * Kotlin makes a handler, watches it and keeps no strong reference. It captures [step]: a
   * lambda capturing nothing is a static Kotlin never collects.
   */
  fun make(step: Int): DeferralCompletedHandler {
    val made = DeferralCompletedHandler { pages += step }
    watched = WeakReference(made)
    return made
  }

  fun isAlive(): Boolean = watched?.get() != null

  /** A ring from [lunchBell]'s handler. */
  fun page() {
    pages++
  }

  fun forget() {
    watched = null
  }
}
