#!/usr/bin/env bash

# Convenience script for building the Uberjar. This is just an entrypoint into the code in `bin/build/src/build.clj`.
#
# Options are passed directly to Clojure with `-X` semantics.
#
#    # Build only the frontend
#    ./bin/build.sh '{:steps [:frontend]}'
#
#    # Build EE version
#    ./bin/build.sh '{:edition :ee}'
#
# You can also specify EE vs OSS by setting the `MB_EDITION` env var.
#
# Before the Clojure build runs, this script publishes the `backend/` Gradle artifacts -- the
# `metabase.backend/clojure-compat` facade and the shaded `metabase.backend/bookmarks` module jar --
# to the local Maven repository. That is a prerequisite of the Clojure basis rather than an optional
# extra: `deps.edn` carries a top-level `metabase.backend/clojure-compat` coordinate, so the
# `clojure` invocation below cannot build its basis at all until the artifact exists.
# `bb backend-publish` is the standalone non-interactive equivalent for the other entry points --
# `clojure -M:run`, `bin/test-agent`, `./bin/mage` and `bun run generate-openapi` -- and is
# documented in `backend/README.md`.
#
# Two post-processing steps then run, each only when the build step that produces its input actually
# ran: the licences of the third-party artifacts shaded into the module jar are appended to
# `resources/license-backend-third-party.txt`, and the module jar itself is embedded in the uberjar
# under `META-INF/metabase-modules/`, where `metabase.compat.ModuleClassLoader` looks for it first.

set -euo pipefail

# switch to project root directory if we're not already there
script_directory=`dirname "${BASH_SOURCE[0]}"`
cd "$script_directory/.."

source "./bin/check-clojure-cli.sh"
check_clojure_cli

source "./bin/clear-outdated-cpcaches.sh"
clear_outdated_cpcaches

# -------------------------------------------------------------------------------------------------
# backend/ (Kotlin) integration.
#
# Every path below is relative to the project root this script cd'd to above.
# -------------------------------------------------------------------------------------------------

backend_directory="backend"
backend_gradle_wrapper="$backend_directory/gradlew"
# The ported module: its Gradle project name, its published artifactId and the basename of its
# licence inventory are all the same string.
module_name="bookmarks"
# The shared Maven groupId of both backend publications, as a coordinate and as a repository path.
module_group="metabase.backend"
module_group_path="metabase/backend"
# Where `metabase.compat.ModuleClassLoader` looks for the copy embedded in a release uberjar before
# falling back to the local Maven repository -- its EMBEDDED_MODULE_DIRECTORY constant.
embedded_module_directory="META-INF/metabase-modules"
# The two generated trust manifests the compat jar carries, and whose contents `ModuleClassLoader`
# compares an artifact against before it loads anything from it (QA finding S7-1). Both are
# `ModuleClassLoader` constants -- MODULES_PROPERTIES_RESOURCE and MODULE_DIGESTS_RESOURCE -- and both
# are merged into the uberjar by the `:uberjar` step along with the rest of the compat jar's contents.
module_coordinate_manifest_entry="metabase/compat/modules.properties"
module_digest_manifest_entry="metabase/compat/module-digests.properties"
# `bin/build/src/build.clj` writes this during the `:licenses` step, and the uberjar's
# `copy-resources!` packages everything in `resources/`, so it also appears at the archive root.
license_report="resources/license-backend-third-party.txt"
license_report_entry="license-backend-third-party.txt"
module_license_inventory="$backend_directory/build/licenses/$module_name-third-party.txt"

# Set by append_module_licenses when it actually appends, and read by embed_module_jar so that the
# copy already packaged inside the uberjar can be refreshed in the same `jar` update.
module_licenses_appended=false

# Read the module version from the single committed source of truth: the version string on the
# `metabase.backend/clojure-compat` coordinate in `deps.edn`. Both backend publications share one
# version -- a hash of the `backend/` sources -- so this is the `bookmarks` version too, and a CI
# check keeps the committed string in step with what the Gradle build computes. `deps.edn` is parsed
# as text on purpose: asking `clojure` for it would require resolving the very artifact we are about
# to publish.
resolve_module_version() {
    # The leading boundary accepts an opening brace as well as whitespace, so the coordinate is found
    # whether it sits on its own line (as it does today) or first in a compactly formatted `:deps`
    # map -- and requiring a boundary at all is what stops a longer symbol ending in the same
    # characters from matching.
    module_version=$(awk -F'"' \
        '$0 ~ /(^|[[:space:]{])metabase\.backend\/clojure-compat[[:space:]]/ && $0 ~ /:mvn\/version/ { print $2; exit }' \
        deps.edn)

    if [ -z "$module_version" ]; then
        echo "Could not read a version for the $module_group/clojure-compat dependency from deps.edn." >&2
        echo "Its top-level :deps entry is what tells this build which backend artifacts to embed; restore it with the version that 'cd $backend_directory && ./gradlew -q printBackendVersion' prints. See backend/README.md." >&2
        exit 1
    fi

    echo "Backend module version is $module_version (from the $module_group/clojure-compat coordinate in deps.edn)."
}

# Publish the backend/ artifacts to the local Maven repository.
#
# The committed Gradle wrapper is invoked directly rather than through `bb backend-publish`, and that
# is a hard requirement rather than a preference: the release build is the `Dockerfile` builder
# stage, which installs a JDK, the Clojure CLI, `uv` and `bun` and *no Babashka*, and
# `.github/actions/prepare-backend/action.yml` installs none either, so a bb-mediated publish would
# break the release build outright. There is one canonical command -- `publishToMavenLocal` against
# the `backend/` project -- invoked from three entry points: this script for the release build,
# `bb.edn`'s `backend-publish` task locally, and `.github/actions/prepare-backend/action.yml` in CI.
# `:<module>:generateLicenseInventory` is named alongside it because the root build wires that task
# into `check` only, and append_module_licenses needs its output without running the test suite.
#
# This runs before the `clojure` invocation below, which is stricter than "before basis creation"
# and deliberately so:
#
#   1. the `:build` alias uses `:extra-paths`/`:extra-deps` rather than `:replace-deps`, so the root
#      `:deps` map -- which carries `metabase.backend/clojure-compat` -- is part of the basis of the
#      `clojure -X:drivers:build:build/all` invocation itself, not merely of something it calls;
#   2. `bin/build/src/build.clj` creates the licence basis from the bare `deps.edn` with no aliases,
#      so the coordinate has to resolve there too; and
#   3. the `:uberjar` step AOT-compiles `src/metabase/api_routes/routes.clj`, which names
#      `metabase.compat.RingEntryPoint`, so the compat classes must be on the compile classpath.
publish_backend_artifacts() {
    echo "Publishing backend/ Kotlin artifacts to the local Maven repository..."

    if [ ! -f "$backend_gradle_wrapper" ]; then
        echo "$backend_gradle_wrapper not found, so the $module_group artifacts that deps.edn depends on cannot be published. See backend/README.md." >&2
        exit 1
    fi

    if [ ! -x "$backend_gradle_wrapper" ]; then
        echo "$backend_gradle_wrapper is not executable. The executable bit is committed, so restore it with 'git checkout -- $backend_gradle_wrapper'. See backend/README.md." >&2
        exit 1
    fi

    # A subshell so this script's working directory stays at the project root. A non-zero exit from
    # it still aborts the build under `set -e`, which is exactly what has to happen: an unpublished
    # facade means the `clojure` invocation below cannot resolve its own basis.
    (
        cd "$backend_directory"
        ./gradlew --no-daemon publishToMavenLocal ":$module_name:generateLicenseInventory"
    )

    echo "Published $module_group artifacts, version $module_version."
}

# Append the shaded module's third-party licence inventory to the backend licence report.
#
# This has to run after the Clojure build: the `:licenses` step writes the report from scratch, so
# appending beforehand would simply be overwritten. Whether the report exists at all is not
# something this script may assume -- `SKIP_LICENSES` is set by two workflows and callers pass step
# subsets -- and a bare existence test cannot tell a report this run produced from one a previous
# build left behind, so the test is against the marker's mtime. `bin/clear-outdated-cpcaches.sh`
# compares files the same way.
append_module_licenses() {
    if [ ! -f "$license_report" ] || [ ! "$license_report" -nt "$build_marker" ]; then
        echo "Skipping the backend module licence append; this build did not write $license_report (SKIP_LICENSES is set, or :licenses was not among the requested steps)."
        return 0
    fi

    # A missing inventory here is a real breakage rather than something to skip past: the shipped
    # report would silently omit Spring, Exposed, Jackson, Kotlin and Hibernate Validator, every one
    # of which is shaded into the module jar.
    if [ ! -f "$module_license_inventory" ]; then
        echo "$module_license_inventory not found, so the licences of the third-party artifacts shaded into the $module_name module jar cannot be added to $license_report." >&2
        echo "It is produced by the Gradle task ':$module_name:generateLicenseInventory', which this script runs before the Clojure build." >&2
        exit 1
    fi

    echo "Appending $module_license_inventory to $license_report..."

    {
        printf '\n'
        printf '%s\n' "--------------------------------------------------------------------------------"
        printf '%s\n' "Third-party artifacts embedded in the shaded backend module"
        printf '%s\n' "$module_group:$module_name:$module_version"
        printf '%s\n' "Each one is shaded into that module's jar and loaded in a child-first classloader,"
        printf '%s\n' "so none of them is on the tools.deps basis that bin/build/src/build.clj walks --"
        printf '%s\n' "which is why the report above does not already list them."
        printf '%s\n' "--------------------------------------------------------------------------------"
        cat "$module_license_inventory"
    } >>"$license_report"

    module_licenses_appended=true
}

# The local Maven repository that `publishToMavenLocal` writes to and `ModuleClassLoader` reads from:
# the `maven.repo.local` system property when set, otherwise `~/.m2/repository`. Gradle takes that
# property from `GRADLE_OPTS`, which is how `backend/README.md` documents overriding it.
local_maven_repository_root() {
    local configured_maven_repository=""

    case "${GRADLE_OPTS:-}" in
        *-Dmaven.repo.local=*)
            configured_maven_repository="${GRADLE_OPTS##*-Dmaven.repo.local=}"
            configured_maven_repository="${configured_maven_repository%% *}"
            ;;
    esac

    if [ -n "$configured_maven_repository" ]; then
        printf '%s\n' "$configured_maven_repository"
    else
        printf '%s\n' "${HOME:-}/.m2/repository"
    fi
}

# Assert that the two manifest attributes the runner image depends on survived the `jar` update,
# restoring the manifest captured beforehand and failing if they did not.
#
# The uberjar's manifest is hand-written by `bin/build/src/build/uberjar.clj` after the uber step
# because tools.build cannot customize it, and a `jar` update reads and rewrites whatever manifest it
# finds. Losing `Main-Class` would break the runner image silently, until someone tried to start it.
verify_uberjar_manifest() {
    local uberjar_path="$1"
    local captured_manifest="$2"
    local manifest_after_directory="$build_work_directory/manifest-after"
    local manifest_after="$manifest_after_directory/META-INF/MANIFEST.MF"

    rm -rf "$manifest_after_directory"
    mkdir -p "$manifest_after_directory"
    jar --extract --file "$uberjar_path" --dir "$manifest_after_directory" META-INF/MANIFEST.MF

    # Manifest lines end CRLF, hence the trailing whitespace class in both patterns.
    if grep -q '^Main-Class: metabase\.core\.bootstrap[[:space:]]*$' "$manifest_after" &&
        grep -q '^Multi-Release: true[[:space:]]*$' "$manifest_after"; then
        return 0
    fi

    echo "Updating $uberjar_path dropped a required manifest attribute: 'Main-Class: metabase.core.bootstrap' and 'Multi-Release: true' must both survive. Restoring the manifest captured before the update." >&2
    jar --update --file "$uberjar_path" --manifest="$captured_manifest"
    echo "Manifest restored from $captured_manifest. The embedding step in bin/build.sh needs fixing before this artifact can ship." >&2
    exit 1
}

# Assert the update added exactly the one nested module jar it was asked to add. Finding none means a
# `-C` pair was silently ignored; finding more than one means a jar for another version is also in
# there, and the host would then have two candidates for one route prefix.
verify_embedded_module_jar() {
    local uberjar_path="$1"
    local expected_entry="$embedded_module_directory/$2"
    local uberjar_listing="$build_work_directory/uberjar-entries.txt"
    local embedded_module_count

    jar --list --file "$uberjar_path" >"$uberjar_listing"

    # awk rather than `grep -c`, which exits non-zero when it counts zero -- a legitimate outcome
    # this function has to report itself rather than have `set -e` abort on.
    embedded_module_count=$(awk -v prefix="$embedded_module_directory/" \
        'index($0, prefix) == 1 && $0 ~ /\.jar$/ { count++ } END { print count + 0 }' \
        "$uberjar_listing")

    if [ "$embedded_module_count" -ne 1 ]; then
        echo "Expected exactly 1 module jar under $embedded_module_directory/ in $uberjar_path, found $embedded_module_count." >&2
        exit 1
    fi

    if ! grep -qxF "$expected_entry" "$uberjar_listing"; then
        echo "$uberjar_path does not contain $expected_entry, so metabase.compat.ModuleClassLoader would fall back to the local Maven repository at run time instead of using the embedded copy." >&2
        exit 1
    fi
}

# The SHA-256 of a file, as lower-case hex, from whatever the platform provides.
#
# Three implementations because the release build and a developer's machine are not the same machine:
# the `Dockerfile` builder stage is Debian (`node:22-bullseye`) and has coreutils `sha256sum`, macOS
# has `shasum`, and `openssl` is the fallback that exists almost everywhere else. The JDK is NOT used
# here even though it is guaranteed present -- a `jshell` or a throwaway class would cost a JVM start
# per call and would be far harder to read than three lines of pipeline.
#
# The result is normalised to lower case and its shape asserted, so a tool whose output format
# changes fails loudly rather than producing a digest that silently never matches.
sha256_of_file() {
    local file_path="$1"
    local digest=""

    if [ ! -f "$file_path" ]; then
        echo "Cannot compute a SHA-256 of $file_path: it is not a regular file." >&2
        exit 1
    fi

    if command -v sha256sum >/dev/null 2>&1; then
        digest="$(sha256sum "$file_path" | awk '{ print $1 }')"
    elif command -v shasum >/dev/null 2>&1; then
        digest="$(shasum -a 256 "$file_path" | awk '{ print $1 }')"
    elif command -v openssl >/dev/null 2>&1; then
        digest="$(openssl dgst -sha256 "$file_path" | awk '{ print $NF }')"
    else
        echo "No SHA-256 tool is available (looked for sha256sum, shasum and openssl), so the module artifact embedded in the release uberjar cannot be verified against the digest the compat artifact records." >&2
        echo "That verification is the release-side half of the artifact-trust control, so the build stops here rather than shipping an unverified artifact." >&2
        exit 1
    fi

    digest="$(printf '%s' "$digest" | tr 'A-F' 'a-f')"

    if ! printf '%s\n' "$digest" | grep -Eq '^[0-9a-f]{64}$'; then
        echo "The SHA-256 tool produced \"$digest\" for $file_path, which is not 64 hex characters." >&2
        exit 1
    fi

    printf '%s\n' "$digest"
}

# Read one `<key>=<value>` line out of an extracted `.properties` file, or print nothing.
#
# A hand-rolled reader rather than a properties parser because the two manifests this build reads are
# generated by `backend/clojure-compat/build.gradle.kts` in exactly one shape -- comment lines, then
# `key=value` with no escapes, no continuations and no whitespace around the separator. Splitting on
# the FIRST `=` is what makes it correct for a value that contains one (a coordinate does not, but a
# reader that assumed so would be wrong for no reason).
read_properties_value() {
    local properties_file="$1"
    local wanted_key="$2"

    awk -v wanted="$wanted_key" '
        /^[[:space:]]*#/ { next }
        index($0, "=") == 0 { next }
        {
            key = substr($0, 1, index($0, "=") - 1)
            value = substr($0, index($0, "=") + 1)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", key)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", value)
            if (key == wanted) { print value; exit }
        }
    ' "$properties_file"
}

# The module manifest key (a route prefix without its leading slash) whose coordinate is the module
# this build is embedding, read from the coordinate manifest rather than hard-coded here.
#
# Derived rather than written down because the key and the artifactId are different strings -- the key
# is `bookmark` and the artifactId is `bookmarks` -- and a second copy of that mapping in a shell
# script is a copy that can drift from the one in the Gradle build. Matching on the coordinate this
# script already knows is exact: `metabase.backend:bookmarks:<version>` appears against exactly one
# key.
module_manifest_key() {
    local coordinate_manifest="$1"
    local coordinate="$module_group:$module_name:$module_version"

    awk -v coordinate="$coordinate" '
        /^[[:space:]]*#/ { next }
        index($0, "=") == 0 { next }
        {
            key = substr($0, 1, index($0, "=") - 1)
            value = substr($0, index($0, "=") + 1)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", key)
            gsub(/^[[:space:]]+|[[:space:]]+$/, "", value)
            # Attribute lines are <key>.provider=... and <key>.sha256=...; the key on a coordinate
            # line is a single path segment and never contains a dot.
            if (index(key, ".") == 0 && value == coordinate) { print key; exit }
        }
    ' "$coordinate_manifest"
}

# Verify the module jar about to be embedded against the digest recorded in the artifact being
# shipped, and refuse to build a release around bytes that do not match (QA finding S7-1).
#
# ### The vector this closes
#
# QA replaced the nested `META-INF/metabase-modules/<module>-<version>.jar` inside a real release
# uberjar with a structurally valid, CRC-clean archive of their own, and the tampered release answered
# HTTP 418 from a provider class they supplied -- arbitrary code execution under the Metabase service
# account. `metabase.compat.ModuleClassLoader` now refuses such an artifact at run time, and this is
# the same check moved to the moment the release is assembled, where a mismatch is a build failure
# rather than a service that will not mount its module.
#
# ### Why the expectation is read out of the UBERJAR
#
# The digest manifest is generated into the compat jar, whose contents the `:uberjar` step merges into
# the release archive, so the copy inside `$uberjar_path` is the very copy the shipped process will
# read at run time. Verifying against it therefore answers exactly the question that matters: will the
# artifact this build is embedding satisfy the trust manifest this build is shipping? Reading the
# expectation from the local Maven repository instead would leave the two able to disagree.
#
# An absent manifest is a hard failure, not a skip. At run time a module with no recorded digest is
# refused (`ModuleClassLoader` fails closed), so an uberjar that does not carry these manifests is one
# whose `/api/bookmark` cannot mount at all -- something a release build should discover here.
verify_module_jar_digest() {
    local module_jar="$1"
    local uberjar_path="$2"
    local trust_directory="$build_work_directory/module-trust"
    local coordinate_manifest="$trust_directory/$module_coordinate_manifest_entry"
    local digest_manifest="$trust_directory/$module_digest_manifest_entry"
    local manifest_key recorded_digest actual_digest expected_provider

    rm -rf "$trust_directory"
    mkdir -p "$trust_directory"
    # `jar --extract` exits 0 and writes nothing for an entry an archive does not contain, so the
    # presence of each file is tested below rather than inferred from the exit status.
    jar --extract --file "$uberjar_path" --dir "$trust_directory" \
        "$module_coordinate_manifest_entry" "$module_digest_manifest_entry"

    if [ ! -f "$coordinate_manifest" ] || [ ! -f "$digest_manifest" ]; then
        echo "$uberjar_path does not carry both module trust manifests: expected $module_coordinate_manifest_entry and $module_digest_manifest_entry." >&2
        echo "Both are generated into the $module_group/clojure-compat jar by its 'generateModulesProperties' and 'generateModuleDigests' tasks, and the :uberjar step merges that jar's contents into the release archive." >&2
        echo "Without them metabase.compat.ModuleClassLoader has no digest to compare an artifact against, and it fails closed rather than trusting one -- so this uberjar could not mount /api/bookmark at run time. Republish the backend artifacts and rebuild: 'cd $backend_directory && ./gradlew publishToMavenLocal'." >&2
        exit 1
    fi

    manifest_key="$(module_manifest_key "$coordinate_manifest")"
    if [ -z "$manifest_key" ]; then
        echo "No module key in $uberjar_path's $module_coordinate_manifest_entry is registered to the coordinate $module_group:$module_name:$module_version." >&2
        echo "The compat jar merged into this uberjar therefore describes a different module version than the one this build is embedding, which means the two came from different Gradle builds. Republish both and rebuild: 'cd $backend_directory && ./gradlew publishToMavenLocal'." >&2
        exit 1
    fi

    recorded_digest="$(read_properties_value "$digest_manifest" "$manifest_key.sha256")"
    if [ -z "$recorded_digest" ]; then
        echo "$uberjar_path's $module_digest_manifest_entry records no '$manifest_key.sha256', so the $module_name module jar cannot be verified against the artifact being shipped." >&2
        echo "It is written by the 'generateModuleDigests' task in backend/clojure-compat/build.gradle.kts. Republish the backend artifacts and rebuild." >&2
        exit 1
    fi
    recorded_digest="$(printf '%s' "$recorded_digest" | tr 'A-F' 'a-f')"

    actual_digest="$(sha256_of_file "$module_jar")"

    if [ "$actual_digest" != "$recorded_digest" ]; then
        echo "REFUSING TO EMBED $module_jar: its SHA-256 is $actual_digest, and the digest recorded for module '$manifest_key' inside $uberjar_path is $recorded_digest." >&2
        echo "The file is a readable jar, so this is not corruption -- these are intact bytes that the build which produced the trust manifest did not see." >&2
        echo "Most likely cause: the compat jar merged into this uberjar and the module jar being embedded came from different Gradle builds. The backend jars are not byte-reproducible, so the recorded digest identifies one build's artifact rather than any build of the same sources; republish both together with 'cd $backend_directory && ./gradlew publishToMavenLocal' and rebuild." >&2
        echo "If a republish does not resolve it, treat $module_jar as untrusted: it is the artifact that would be loaded, in a child-first classloader, in the same JVM as the Metabase application." >&2
        exit 1
    fi

    expected_provider="$(read_properties_value "$coordinate_manifest" "$manifest_key.provider")"
    echo "Verified $module_jar against the digest recorded in $uberjar_path (module '$manifest_key', sha256 $actual_digest${expected_provider:+, provider $expected_provider})."
}

# Write a SHA-256 checksum file next to the release uberjar.
#
# ### What it is for, and what it is not
#
# The digest check above pins the MODULE artifact to the compat artifact that carries its expected
# digest -- and both of those live inside the uberjar, so an attacker who can rewrite the release
# archive can adjust them consistently. That is the limit of an inside-the-artifact trust anchor, and
# it is the reason QA asked for a checksum at this outer layer: it gives whoever distributes, mirrors
# or deploys the artifact a value they can compare out of band, and it is what a downstream consumer
# verifies BEFORE the JVM ever runs the code inside.
#
# It is a checksum and not a signature. It does not prove who produced the artifact, and an attacker
# who can rewrite the uberjar can rewrite a sidecar sitting beside it; its value is entirely in being
# published or transported through a different channel than the jar. Signing the release is the
# strictly stronger control and needs a key-custody decision that is out of this change's scope.
#
# Written in the two-space `sha256sum -c` format, so verification is `sha256sum -c metabase.jar.sha256`
# (or `shasum -a 256 -c`) with no arguments, from the directory holding the jar. The basename rather
# than the path, so the file stays valid wherever the pair is copied to.
write_uberjar_checksum() {
    local uberjar_path="$1"
    local checksum_path="$uberjar_path.sha256"
    local uberjar_digest

    uberjar_digest="$(sha256_of_file "$uberjar_path")"
    printf '%s  %s\n' "$uberjar_digest" "$(basename "$uberjar_path")" >"$checksum_path"

    echo "Wrote $checksum_path ($uberjar_digest). Verify with 'cd $(dirname "$uberjar_path") && sha256sum -c $(basename "$checksum_path")'."
}

# Embed the shaded module jar in the uberjar, at the path ModuleClassLoader looks in first.
#
# The module jar is deliberately not a `deps.edn` dependency: putting it on the parent classpath
# would place Jakarta Servlet 6.1 beside Jetty EE9's 5.0 in the same packages, the exact collision
# the child-first classloader exists to avoid. A release build therefore has to carry it as a
# resource instead. The JDK's `jar` is used rather than `zip`, because the Docker builder stage
# installs a JDK and neither `zip` nor `unzip`.
embed_module_jar() {
    local uberjar_path="target/uberjar/${MB_JAR_FILENAME:-metabase.jar}"
    local module_jar_name="$module_name-$module_version.jar"
    local published_module_jar built_module_jar module_jar uberjar_stage manifest_before_directory
    local -a jar_update_arguments

    if [ ! -f "$uberjar_path" ] || [ ! "$uberjar_path" -nt "$build_marker" ]; then
        echo "Skipping the backend module jar embedding; this build did not produce $uberjar_path (the :uberjar step was not among the requested steps)."
        return 0
    fi

    published_module_jar="$(local_maven_repository_root)/$module_group_path/$module_name/$module_version/$module_jar_name"
    # The Shadow plugin publishes the shaded jar with no classifier while the thin jar is classified
    # `plain`, so both live in build/libs and the exact file name is named here rather than globbed.
    built_module_jar="$backend_directory/$module_name/build/libs/$module_jar_name"

    if [ -f "$published_module_jar" ]; then
        module_jar="$published_module_jar"
    elif [ -f "$built_module_jar" ]; then
        module_jar="$built_module_jar"
    else
        echo "Cannot find the shaded $module_name module jar for version $module_version." >&2
        echo "Looked for $published_module_jar and $built_module_jar." >&2
        echo "Both are produced by 'cd $backend_directory && ./gradlew publishToMavenLocal'. If the version it builds differs from the $module_group/clojure-compat coordinate in deps.edn, update that coordinate to what 'cd $backend_directory && ./gradlew -q printBackendVersion' prints." >&2
        exit 1
    fi

    # Verified BEFORE the copy, so an artifact that is not the one this build produced is never staged,
    # never written into the archive and never present in a release that someone might ship anyway
    # (QA finding S7-1).
    verify_module_jar_digest "$module_jar" "$uberjar_path"

    uberjar_stage="$build_work_directory/uberjar-stage"
    rm -rf "$uberjar_stage"
    mkdir -p "$uberjar_stage/$embedded_module_directory"
    cp "$module_jar" "$uberjar_stage/$embedded_module_directory/$module_jar_name"

    # `jar` resolves only the ONE file that follows each `-C`, so every entry carries its own pair.
    # Naming the entries individually also keeps the update from sweeping in a directory tree.
    jar_update_arguments=(-C "$uberjar_stage" "$embedded_module_directory/$module_jar_name")

    # The `:licenses` step runs before `:uberjar` and `copy-resources!` packages `resources/`, so the
    # archive already holds a copy of the licence report as it was *before* the append above.
    # Refreshing it in the same update keeps the artifact we ship consistent with the report on disk;
    # it costs one extra staged file and no additional rewrite of a 600 MB archive.
    if [ "$module_licenses_appended" = true ]; then
        cp "$license_report" "$uberjar_stage/$license_report_entry"
        jar_update_arguments+=(-C "$uberjar_stage" "$license_report_entry")
    fi

    manifest_before_directory="$build_work_directory/manifest-before"
    rm -rf "$manifest_before_directory"
    mkdir -p "$manifest_before_directory"
    jar --extract --file "$uberjar_path" --dir "$manifest_before_directory" META-INF/MANIFEST.MF

    echo "Embedding $module_jar in $uberjar_path as $embedded_module_directory/$module_jar_name..."
    jar --update --file "$uberjar_path" "${jar_update_arguments[@]}"

    verify_uberjar_manifest "$uberjar_path" "$manifest_before_directory/META-INF/MANIFEST.MF"
    verify_embedded_module_jar "$uberjar_path" "$module_jar_name"

    echo "Embedded $embedded_module_directory/$module_jar_name in $uberjar_path."

    # Last, so the checksum covers the archive as it will ship: every update this script makes to the
    # uberjar -- the embedded module jar and the refreshed licence report -- is already in it.
    write_uberjar_checksum "$uberjar_path"
}

resolve_module_version
publish_backend_artifacts

# A marker whose mtime is the start of the Clojure build, so the post-processing steps can tell an
# artifact this run produced from one an earlier build left behind. Everything temporary lives under
# this directory and is removed on exit, so nothing lands in the working tree.
build_work_directory="$(mktemp -d "${TMPDIR:-/tmp}/metabase-build.XXXXXX")"
trap 'rm -rf "$build_work_directory"' EXIT
build_marker="$(mktemp "$build_work_directory/build-marker.XXXXXX")"

clojure -X:drivers:build:build/all "$@"

append_module_licenses
embed_module_jar
