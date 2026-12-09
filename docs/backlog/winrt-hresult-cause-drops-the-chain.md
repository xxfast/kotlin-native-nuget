# A mapped WinRT cause drops the cause chain below it

Found closing slice 7 (ADR-245 decision 7, #623). Open decision for the maintainer.

Symptom: when a WinRT failure is the cause of a Kotlin exception, the cause is mapped from its HRESULT and becomes the `InnerException`. The CsWinRT exception has no inner exception slot, so any cause below it is dropped.

Options: accept it and keep it documented, or carry the dropped chain in `Data` (the mapped cause keeps its own Kotlin type and trace there).
