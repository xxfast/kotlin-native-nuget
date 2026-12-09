# A legacy suspend or Flow route with two COM arguments has no owner for the second if the first read throws

Found in the slice 5 review round (ADR-245, #631 review). Not reproduced and not fixed.

Shape: on a legacy `suspend` or `Flow` route that receives two owned COM pointers, if Kotlin's read of the first argument threw, the second argument's reference would have no owner and would leak.

Why it is not fixed: no input was found that makes that read throw for a runtime class. A value class that rejects the value is refused at that position, a C#-disposed argument still wraps, and a null throws in C# first.

Hardening: one `finally` that releases every received pointer. It is cheap, and will be revisited with WinRT interfaces (slice 6), where the read does a QueryInterface that can fail.
