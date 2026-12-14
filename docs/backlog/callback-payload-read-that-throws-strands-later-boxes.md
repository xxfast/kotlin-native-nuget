# A throwing payload read strands the later boxes of a lambda with no runtime-class payload

Found closing out the `kotlin-winrt` runtime-class crossing (ADR-245, #623 slice 4). Older than that slice, on `main`.

Repro: a lambda with several box payloads reads them one after another. If an earlier read throws, for example a value class whose `init` check re-runs on read, the later `StableRef` boxes are never read or disposed and stay live.

Cause: only a delegate with a runtime-class payload claims each slot and frees the unread ones in a `finally` (`NugetWinRT.Claim`, ADR-245 decision 4). Every other delegate keeps its shipped text.

Fix shape: give every multi-payload delegate the same claim and `finally`. It changes `test-library` output.

Coverage gap: no row throws from the first read of a multi-payload lambda with plain payloads.
