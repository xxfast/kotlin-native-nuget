# The HRESULT mapping helper renders in every module's Interop.cs

Found in the slice 7 review (ADR-245 decision 7, #633). Open decision for the maintainer.

The `MapHResult` helper names no WinRT type, so it renders in every module's `Interop.cs`, about 45 lines, WinRT or not. The alternative is one arm in `KotlinException.CreateMapped` in the shared `Kotlin.Native.Interop` package, which every module already references.

Trade-off: the generated helper keeps the contract package unchanged and both producers of a superset module render the same text; the package arm removes the lines from every module but changes the contract package.
