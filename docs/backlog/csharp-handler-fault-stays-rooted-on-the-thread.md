# A C# exception thrown in a handler WinRT invoked stays rooted on the thread

Found in the review round of the `kotlin-winrt` delegate crossing (ADR-245, #623 slice 9, #635).

Symptom: a C# handler Kotlin gave to WinRT throws when WinRT invokes it (`Deferral.Complete()` on a handler that throws). WinRT swallows the failure, and the exception, with everything it references, stays referenced from the thread's last-fault slot until the next bridge crossing on that thread clears it. A `WeakReference` to the exception's payload stays alive. Pre-existing for plain C# lambdas Kotlin calls.

Cause: the fault is stashed when C# reports it to Kotlin, and only a bridge frame returning on that thread clears it. A WinRT-initiated call has no such frame.

Fix shape: needs an in-flight marker, which means a per-thread export depth on every export or an ABI change. Options considered: a depth marker, an adapter-strong and thread-weak reference, or no stash for delegates.

Coverage gap: the leak row `AFaultWinRTCarried_LeavesNothingRootedOnTheThread` in `WinRTLeakTests/DelegateLeakTests.cs` is `Skip`'d and goes red when unskipped.
