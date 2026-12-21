# Generate models

Regenerate the committed model catalogs with `bb generate-models`, fix every
warning it reports, and commit the results.

## Goal

Run the generator, keep the catalog files it writes, and leave generation
warning-free. Both the regenerated catalogs and any canonical-ref fixes belong
in the commit — a clean run with no warnings still produces catalog updates
that must be kept and committed.

Warnings mean a CommandCode canonical ref points at a catalog id that no longer
exists, so the affected endpoint silently falls back to conservative defaults.

## Steps

1. Run generation and capture its output:

   ```sh
   bb generate-models
   ```

2. Check the output for warnings. Each warning has the form:

   ```text
   Warning: CommandCode canonical ref <commandcode-id> -> <provider> <canonical-id> did not resolve — falling back to conservative defaults.
   ```

   If there are warnings, fix them in steps 3–8. If there are none, skip the
   ref-fix steps and continue at step 9 (validation, tests, and commit).

3. Open `../ai/src/kmet/ai/model_gen.clj` and find the matching entry in
   `commandcode-canonical-refs`.

4. Find a catalog that still serves the same weights. Search committed catalogs
   for the unresolved canonical id or the CommandCode endpoint id:

   ```sh
   grep -R "<canonical-id-or-endpoint-id>" ../ai/src/kmet/ai/model_data/*.edn
   ```

   Prefer a catalog whose entry:
   - has the same or closest model id
   - has `:reasoning true` when the endpoint should reason
   - has sensible `:input` and `:max-tokens`
   - is already used as canonical for sibling models, when possible

5. Update the ref in `commandcode-canonical-refs` to `[<provider> "<new-id>"]`.

6. If the endpoint is endpoint-bound rather than model-bound, keep it in
   `commandcode-no-compat-refs` so `:thinking-format` is not transferred.

7. Update any tests that assert the old ref or old canonical id, especially
   `../ai/test/kmet/ai/test_model_data.clj`.

8. Regenerate catalogs:

   ```sh
   bb generate-models
   ```

   Repeat steps 3–8 until `bb generate-models` completes successfully with no
   errors and no warnings.

9. Verify generation is clean and committed data is valid:

   ```sh
   bb generate-models 2>&1
   bb check-model-data
   ```

   Both commands must succeed, and the generation output must contain no
   `Warning:` lines.

10. Run the `../ai` test suite and fix any failures it reports:

    ```sh
    (cd ../ai && bb test)
    ```

    Regenerate and re-run the suite after a fix until it passes.

11. Run the affected tests here:

    ```sh
    bb test-changed
    ```

12. Commit all resulting changes. The regenerated catalogs and any ref or test
    fixes live in the sibling `../ai` repository; commit them there. If this
    repository also changed, commit those changes here too. Use concise commit
    messages and do not leave generated catalog changes uncommitted.

## Notes

- Never revert or discard `../ai/src/kmet/ai/model_data/*.edn` changes produced
  by `bb generate-models`. Upstream catalog updates are expected output, not
  noise; keep them when there are no warnings as well as when fixing refs.
- Do not hand-edit generated provider catalogs to silence warnings; fix the
  canonical ref in `model_gen.clj` and regenerate.
- A ref must point to an id that exists in the selected provider catalog.
- Keep fixes focused on unresolved refs and affected tests; do not hand-edit
  unrelated model entries.
- The task is complete only after the changes are committed.
