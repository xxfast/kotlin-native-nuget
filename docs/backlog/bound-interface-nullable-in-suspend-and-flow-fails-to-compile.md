# A nullable bound interface in a `suspend` return or `Flow` element fails to compile

Found while binding a bound interface at property and nullable result positions (ADR-245 slice 2). Both predate slice 2. Slice 5 (async and collections) must close both.

- `suspend fun later(): IFeedable?` spells the result `Task<IFeedable?>`, and the generated C# fails CS0246: the bound type is not spelled through its `global::` name on this route.
- `fun flow(): Flow<IFeedable?>` spells `KotlinFlow<global::Interop.IFeedable?>`, and the generated C# fails CS0234: the `Interop` namespace qualifier does not exist for the bound type.

Slice 2 only binds the synchronous nullable result and the property. Neither shape has a fixture, so no row pins the failure or its fix. The non-null `suspend` and `Flow` shapes are the slice 5 scope already, so the fix should land with them and add a `Barn`-style fixture for the nullable twins.
