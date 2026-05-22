# Changelog

All notable changes to the Laravel Custom Policy Navigator plugin are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.0.4]
### Added
- Detect the array form `->can('ability', ['binding1', 'binding2'])` used by `Route::can(...)`. Cmd+Click on the ability now resolves the policy via the first array element; remaining entries are treated as extra arguments passed to the policy method (matching Laravel's behavior).
- Autocomplete binding names inside the `->can()` array literal, scoped to the current route file's PoliciesMap.
- Ability autocomplete now resolves the subject through the first element of an array literal when the array form is used.

## [1.0.3]
### Added
- Plugin icon.

### Changed
- Project licensed under MIT.

## [1.0.2]
### Fixed
- Deprecated PhpStorm API usages replaced with current equivalents.

## [1.0.1]
### Fixed
- Strict route-file matching in policy map lookup so bindings resolve to the correct route group.

## [1.0.0]
### Added
- Initial release: Cmd+Click navigation from `->can('ability', 'binding'|Model::class)` to the matching policy method.
- Ability and binding autocomplete scoped to the current route group.
- Configurable `policy-index.json` path (Settings → Tools → Custom Policy Navigator).
- One-click "Reload Policy Index" action.
