# A kotlin-winrt type the consumer's projection lacks fails the pre-pack compile

Found in the slice 7 review (ADR-245, #633).

Symptom: a `kotlin-winrt` type that the consumer's C# projection does not have is accepted by the processor, then the pre-pack compile fails on the branch that lacks it. Two cases: an AllJoyn enum is in the 19041 Kotlin projection and absent from the 26100 CsWinRT 3 reference, and `IAppInfoStatics` is internal in 26100.

Status: the mechanism (refuse at processing time, or gate the member) is being decided with the interface slice.
