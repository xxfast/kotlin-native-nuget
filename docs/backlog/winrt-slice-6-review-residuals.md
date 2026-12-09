# Residuals from the slice 6 review round

Found in the review fix round of the `kotlin-winrt` interface crossing (ADR-245, #623 slice 6, #632).

- A failed interface query surfaces as an `InvalidCastException` on every route except two: the `StateFlow` `_value` and `_has_value` exports, and the held `MutableStateFlow` and `MutableSharedFlow` acquire exports. An interface argument or receiver there still aborts the host when the query fails.
