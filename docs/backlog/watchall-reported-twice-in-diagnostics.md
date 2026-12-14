# Studio.watchAll is reported twice in the diagnostics

Found in the slice 5 review (ADR-245, #623). Reported by the implementer, not traced here.

Symptom: one skipped member, `Studio.watchAll` in the WinRT fixture, appears twice in the build's diagnostics: once from the plan and once from the legacy route.

Cause and fix shape: not established. Likely the two routes both report the same refusal; deduplicate by declaration and reason.

Coverage gap: no test counts the warnings of one skipped member.
