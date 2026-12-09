# A bound C# interface has no equality across crossings on the GCHandle wire

Found in slice 5 (ADR-245, #623). A known limitation, pinned by `GranaryTests.KnownLimitation_ACSharpObjectCrossedTwice_IsTwoUnequalKotlinProxies`, not intended behaviour.

Symptom: a C# object that crosses into Kotlin twice is two unequal Kotlin proxies, so `===`, `Set.contains` and `Map.get` on a crossed key miss. Reproduced by `Granary.sameKotlinObject`, `flockContains` and `tagLookup`.

Cause: a reverse proxy over a C# object has never had `equals` or `hashCode` (ADR-089's identity table runs from a Kotlin object to one C# bridge). Each crossing mints a fresh proxy.

The COM wire is unaffected: a `kotlin-winrt` object matches by COM identity (`Playlist.shelve`, `isQueued`).

Workaround: compare by a domain key, as the `Granary` fixture does by name.

Fix shape, not designed: an equality over the C# object behind the proxy (a `GCHandle` target comparison on the C# side), or an identity table from C# object to proxy.
