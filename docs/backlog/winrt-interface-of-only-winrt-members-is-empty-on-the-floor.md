# An interface of only WinRT members is empty on the net10.0 floor

Found closing out the `kotlin-winrt` runtime-class crossing (ADR-245, #623 slice 4).

Symptom: with `mingwX64` as the only producer, a Kotlin interface whose every member names a `kotlin-winrt` type ships to a `net10.0` or below-gate consumer as an interface with no members. The consumer can name and implement it, but it has nothing to implement or call.

Cause, from the member-level gating in `cir/CirWinRTMembers.kt`: each member that names a WinRT type gets its own `winrt` region (`member:<Owner>.<Name>`), and the interface declaration, which names none, stays outside every region.

Coverage gap: `Tier1WinRTPositionMatrixTest` compiles the dropped-region view, so the empty interface compiles; nothing asserts it should instead be gated whole.

Fix shape: gate an interface whose members are all gated, together with the bridge arms that mention it. With a second producer that has the interface, rule (b) would not gate it either, so decide the rule for both cases.

Unverified: how the empty interface looks under two producers where the Linux one has no such interface (the interface key is then Windows-only and gates whole).
