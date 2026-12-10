# A Kotlin-made lambda or delegate that throws terminates the process

Found in the review round of the `kotlin-winrt` delegate crossing (ADR-245, #623 slice 9, #635).

Symptom: C# invokes a delegate (or plain `Func`/`Action`) that Kotlin made, and the Kotlin lambda throws. The exception does not reach C#: the host process ends with the Kotlin message (`kotlin.IllegalStateException: Oreo broke the bowl`). Reproduced with a `kotlin-winrt` delegate; the same export serves plain Kotlin lambdas, so it is pre-existing for them.

Cause: the `nuget_funcN_invoke` exports have no `errorOut` slot, so a throw escapes the `@CName` function.

Fix shape: an ABI change. Add an error slot to `nuget_funcN_invoke` (and its C# declarations), or add checked twins of the exports. This is a break to a shared export, so it needs its own ADR.

Coverage gap: the runtime row `AThrowingKotlinHandler_SurfacesInCSharp` in `WinRTIntegrationTests/DelegateTests.cs` is `Skip`'d, because running it would end the test host.
