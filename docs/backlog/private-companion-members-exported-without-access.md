# A private companion object's members get exports that do not compile

Found in the slice 7 review (ADR-245, #633). Pre-existing, not WinRT-specific.

Symptom: the generated `@CName` exports for a `private companion object`'s members fail the Kotlin compile with `Cannot access 'companion object Companion': it is private`. Reproduced with a plain `Int` member and no WinRT.

Cause: not traced; the exports are emitted for a companion whose visibility makes it unreachable from the generated file. Likely the companion's visibility is not checked when its members are exported.

Merge note: the slice 5 branch has a related line, "a private companion const is exported as public" (`private-companion-const-exported-as-public.md`), not visible from this branch. Merge the two when they meet.

Coverage gap: no test has a private companion.
