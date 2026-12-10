# A value class parameter on the `ByteArray` wire with a default binds only the zero-argument form

Found closing out the `kotlin-winrt` struct crossing (ADR-245, #623 slice 8). Pre-existing, reported by the implementer.

Symptom: a function with a parameter of a `ByteArray`-wire value class (a `kotlin-winrt` struct is one) and a default value binds only the overload without that argument. The full form is absent from C#, and no diagnostic says so.

Cause: not established.

Coverage gap: no fixture gives a default to a `ByteArray`-wire value class parameter.

Fix shape: bind both forms as the other defaulted parameters do, or name the drop.
