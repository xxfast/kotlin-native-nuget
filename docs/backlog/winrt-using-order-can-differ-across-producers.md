# The `using` order special case can differ across producers

Found while staging the `kotlin-winrt` superset package (ADR-246, #623 slice 3).

`CirTranslator` adds `System.Collections.Generic` to the file's `using` list in two places: right after the threading usings when a list, map or set is planned, and after `System.Threading.Channels` when only a `Flow` needs it. The `using` lines sit outside every region, so two producers that plan different things (say only the Windows producer plans a list) can emit the same usings in a different order, and the token comparison reports a difference at the `using` list.

It fails `nugetStageInterop` loudly and never ships wrong output. Nothing in the fixtures plans a collection on one producer only, so no test reaches it.

Fix shape: emit the usings in one fixed order whatever was planned, or wrap the conditional ones in a helper region. Add a Tier 1 case where one producer plans a list and another plans only a `Flow`.
