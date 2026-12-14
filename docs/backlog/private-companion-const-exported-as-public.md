# A private companion const is exported as public

Found in the slice 5 review (ADR-245, #623). Older than that slice. Reported by the implementer, not reproduced or traced here.

Symptom: a `private const val` in a companion object appears as a public member of the generated C# type.

Cause and fix shape: not established. Check the const export route's visibility test before the fix.

Coverage gap: no fixture declares a private companion const.
