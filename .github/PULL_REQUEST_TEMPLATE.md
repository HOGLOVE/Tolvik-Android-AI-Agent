## Summary

<!-- Concisely describe the problem this PR solves, the scope of changes, and the core approach. -->

## Related Issues

<!-- e.g. Closes #123 -->

## Type of Change

- [ ] Bug fix
- [ ] New feature
- [ ] Refactor or performance improvement
- [ ] Documentation or CI

## Verification

- [ ] `STATIC_CHECK_ALL=1 sh tools/checks/static-check.sh` passes
- [ ] `sh tools/checks/i18n-audit.sh` passes
- [ ] `./gradlew :app:testDebugUnitTest --no-daemon` passes
- [ ] `./gradlew :app:lintDebug --no-daemon` passes with no new warnings

## Repository Checklist

- [ ] No secrets, keystores, personal paths, external `.toolpkg` archives, or internal handoff files committed
- [ ] Preserves the generic host architecture (no hardcoded third-party plugin branches in `app/src/main/java`)
- [ ] Preserves `targetSdk = 28` (required for the embedded PRoot W^X runtime)
- [ ] Updated relevant documentation if user-visible settings or architectural behavior changed
