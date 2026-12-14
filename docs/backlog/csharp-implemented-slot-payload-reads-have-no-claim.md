# A C#-implemented interface slot reads its payloads with no claim

Found closing out the `kotlin-winrt` runtime-class crossing (ADR-245, #623 slice 4). Older than that slice, on `main`.

Repro: a Kotlin interface C# implements, with a slot taking several box payloads. The bridge reads the payloads one after another. If the first read throws, the later boxes are stranded.

Cause: the claim and `finally` of the callback delegates (`NugetWinRT.Claim`) are not applied to interface bridge slots.

Fix shape: apply the same claim to the slot reads.

Coverage gap: no row throws from the first payload read of an implemented slot.
