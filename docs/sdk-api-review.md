# Public SDK API review

Use the questions that apply when changing what an integrator can call, must supply, or can observe. A new default, a change in ownership or different retry behavior can affect callers with identical signatures.

## Read the call site

- [ ] **Purpose and naming.** Write the shortest realistic call before and after the change. Does each public type, overload or option serve a distinct caller need? Choose names and argument labels that describe the value or effect in context.
- [ ] **Discoverability.** Can a caller find the feature from its entry point and imports? Group related contracts by responsibility and keep implementation details internal. Split a file when you can name the responsibility moving out and identify who owns the remaining state. Put public members first, then internal integrations and private helpers. Group overloads and preserve order where initialization or serialized values depend on it.
- [ ] **Inputs and defaults.** Put the subject and other required inputs first, optional settings next, and a trailing callback last where idiomatic. Remove values the SDK already knows. Group inputs that belong together. Try both the default call and one real customization. Check omission, an explicit empty value, and whether copying settings preserves caller policy.

## Follow the operation

- [ ] **Valid states.** Can a caller mix up IDs, construct conflicting flags, or pass a result from the wrong stage? A closed label may suit an enum. Cases with different required data may suit a sealed type or an enum with associated values. Check construction, copying, restoration and each public language binding.
- [ ] **Ownership and effects.** Identify who decides, who owns the resource, and which call performs an observable effect. Where trust, consent or sensitive data is involved, preserve the selected policy through execution. Recheck facts that can change between review and use.
- [ ] **Failures and lifetime.** Trace the success path and the realistic ways the operation can fail. If a call can be cancelled, retried or resumed, what has already happened, what survives restart and what can safely run again? Check error delivery and cleanup through the public entry point. For an event stream, explain what a late subscriber can observe.

## Check what ships

- [ ] **Consumers and platforms.** Use public imports from a real caller in each affected language. Compare the meaning of labels, optional values, errors and results. Explain intentional platform differences. Inspect the generated or packaged surface for accidental exports.
- [ ] **Compatibility.** For released contracts, check affected source calls, binaries, wire formats and stored records against the supported version. Named arguments, new exhaustive cases and changed defaults deserve review. Give callers a migration path for an intentional break.
- [ ] **Examples and proof.** Update the declaration reference, the guide that teaches the operation, and any import or migration map. Compile a representative example. For a changed guarantee, show one valid use and one credible misuse or failure, and where the compiler, constructor or running SDK handles it.

In the PR, link the changed call site or example, state any compatibility impact and point to the check that exercises the guarantee. A short explanation of a deliberate trade-off is more useful than a count of parameters or lines.
