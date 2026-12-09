# A WinRT failure on the plain net10.0 floor is a generic KotlinException

Found closing slice 7 (ADR-245 decision 7, #623). Open decision for the maintainer.

Symptom: the HRESULT mapping (`ObjectDisposedException` for `RO_E_CLOSED` and so on) renders in the Windows branch only. A consumer on the plain `net10.0` floor, with no Windows branch, gets the generic `KotlinException` for the same failure.

Why: ADR-245 asked for a `Marshal.GetExceptionForHR` fallback on the floor. It is not built, because an ungated fallback would make a Windows producer and a Linux producer differ outside the markers, which ADR-246 forbids.

Options: accept the floor behaviour and keep it documented, or find a fallback that both producers can render identically.
