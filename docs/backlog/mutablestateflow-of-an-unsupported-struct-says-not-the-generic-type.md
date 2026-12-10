# A `MutableStateFlow` of an unsupported struct skips with "not the generic type"

Found closing out the `kotlin-winrt` struct crossing (ADR-245, #623 slice 8). Wording only.

Symptom: a `MutableStateFlow<SortEntry>` (a non-blittable struct) skips with a reason ending "but not the generic type", although the type is not generic and the cause is the struct. `StateFlow` and `Flow` of the same struct name the struct.

Cause: not established; the refusal for the `MutableStateFlow` route does not carry the element's skip code. Related wording item: the sealed-type `suspend` and `Flow` message in ROADMAP Phase 4.

Fix shape: carry the element's refusal into the message.
