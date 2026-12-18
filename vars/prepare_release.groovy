// Copyright The Mbed TLS Contributors
// SPDX-License-Identifier: Apache-2.0

import com.cloudbees.groovy.cps.NonCPS
import hudson.model.Cause
import hudson.model.Run
import hudson.model.User
import hudson.tasks.Mailer
import org.mbed.tls.jenkins.BranchInfo

@NonCPS
private static boolean valid_signoff(Run build, String name, String email) {
    def cause = build.getCause(Cause.UserIdCause)
    def user = cause?.userId ? User.getById(cause.userId, false) : null
    return user != null && user.fullName == name &&
        user.getProperty(Mailer.UserProperty)?.address == email
}

private void validate_parameters() {
    if (!env.JOB_BASE_NAME.contains('restricted') || !env.GIT_CREDENTIALS_ID) {
        error 'Use a restricted job with existing checkout credentials.'
    }
    if (!(env.MBED_TLS_VERSION ==~ /4\.\d+\.\d+/) ||
        !(env.TF_PSA_CRYPTO_VERSION ==~ /1\.\d+\.\d+/)) {
        error 'Supply a 4.x.y Mbed TLS version and a 1.x.y TF-PSA-Crypto version.'
    }
    if (!(env.RELEASE_DATE ==~ /\d{4}-\d{2}-\d{2}/)) {
        error 'Supply RELEASE_DATE as YYYY-MM-DD.'
    }
    java.time.LocalDate.parse(env.RELEASE_DATE)
    if (!(env.RC_ITERATION ==~ /0|[1-9]\d*/)) {
        error 'RC_ITERATION must be 0 or a positive integer.'
    }
    ['SO_CRYPTO', 'SO_TLS', 'SO_X509'].each { name ->
        if (env[name] && !(env[name] ==~ /[0-9]+/)) {
            error "$name must be blank or a non-negative integer."
        }
    }
    if (!env.MBED_TLS_BRANCH) {
        error 'Supply MBED_TLS_BRANCH.'
    }
    ['MBED_TLS_BRANCH', 'TF_PSA_CRYPTO_BRANCH', 'FRAMEWORK_BRANCH'].each { name ->
        if (env[name] && !(env[name] ==~ /[a-zA-Z0-9_][a-zA-Z0-9_.\/-]*/)) {
            error "Expected one branch, tag or commit for $name."
        }
    }
    if (!env.GIT_USER_NAME || !env.GIT_USER_EMAIL ||
        !valid_signoff(currentBuild.rawBuild, env.GIT_USER_NAME, env.GIT_USER_EMAIL)) {
        error 'The Git sign-off name and email must match the Jenkins user starting the build.'
    }
}

void run_job() {
    env.RC_ITERATION = env.RC_ITERATION ?: '0'
    validate_parameters()
    environ.set_release_environment('mbedtls')

    if (env.TF_PSA_CRYPTO_BRANCH || env.FRAMEWORK_BRANCH) {
        currentBuild.description = 'Test build with submodule overrides'
    }

    def info = new BranchInfo(repo: 'mbedtls', branch: env.MBED_TLS_BRANCH)
    String platform = 'ubuntu-24.04-amd64'
    analysis.main_record_timestamps('prepare_release') {
        stage('init-docker-images') {
            parallel(gen_jobs.gen_dockerfile_builder_job(platform))
        }
        lock(label: 'mbedtls-build-slot', quantity: 1, priority: 5) {
            parallel(gen_jobs.gen_docker_job(
                [post_success: { common.archive_release_artifacts(info) }],
                info, 'prepare-rc', 'container-host', platform, preparation_steps()))
        }
    }
}

// Appended to the standard gen_docker_job shell setup (set -eux).
private String preparation_steps() {
    // Pass only the release parameters to the existing Docker runner. Quote
    // each value as a shell literal, including names containing apostrophes.
    def assignments = [
        'MBED_TLS_BRANCH', 'TF_PSA_CRYPTO_BRANCH', 'FRAMEWORK_BRANCH',
        'MBED_TLS_VERSION', 'TF_PSA_CRYPTO_VERSION', 'RELEASE_DATE', 'RC_ITERATION',
        'SO_CRYPTO', 'SO_TLS', 'SO_X509', 'GIT_USER_NAME', 'GIT_USER_EMAIL'
    ].collect { name ->
        def value = (env[name] ?: '').replace("'", "'\"'\"'")
        "${name}='${value}'"
    }.join('\n')
    return assignments + '''
export GIT_AUTHOR_NAME="$GIT_USER_NAME" GIT_COMMITTER_NAME="$GIT_USER_NAME"
export GIT_AUTHOR_EMAIL="$GIT_USER_EMAIL" GIT_COMMITTER_EMAIL="$GIT_USER_EMAIL"
out="$PWD/release-artifacts"
mkdir "$out"
suffix=rc
if [ "$RC_ITERATION" != 0 ]; then suffix="rc$RC_ITERATION"; fi
tls="mbedtls-$MBED_TLS_VERSION"
crypto="tf-psa-crypto-$TF_PSA_CRYPTO_VERSION"

# Each checkout must be an actual repository, including the two framework copies.
for repo in framework tf-psa-crypto tf-psa-crypto/framework; do
    test -e "$repo/.git"
done
tls_base=$(git rev-parse HEAD)
crypto_base=$(git -C tf-psa-crypto rev-parse HEAD)
framework=$(git -C framework rev-parse HEAD)
test "$framework" = "$(git -C tf-psa-crypto/framework rev-parse HEAD)"
if [ -z "${TF_PSA_CRYPTO_BRANCH:-}" ]; then
    test "$crypto_base" = "$(git rev-parse HEAD:tf-psa-crypto)"
fi
if [ -z "${FRAMEWORK_BRANCH:-}" ]; then
    test "$framework" = "$(git rev-parse HEAD:framework)"
    test "$framework" = "$(git -C tf-psa-crypto rev-parse HEAD:framework)"
fi
{
    echo "$MBED_TLS_BRANCH $tls_base"
    echo "tf-psa-crypto ${TF_PSA_CRYPTO_BRANCH:-pinned} $crypto_base"
    echo "framework ${FRAMEWORK_BRANCH:-pinned} $framework"
    echo "release date $RELEASE_DATE"
    echo "SO versions crypto=${SO_CRYPTO:-unchanged} tls=${SO_TLS:-unchanged} x509=${SO_X509:-unchanged}"
    git submodule status --recursive
} > "$out/commits.txt"

update_pointer() {
    if ! git diff --quiet --ignore-submodules=none HEAD -- "$1"; then
        git add -- "$1"
        git commit -s -m "Updated $1 submodule" -- "$1"
    fi
}

prepare_rc() {
    git checkout -b "$1.$suffix"
    if [ -n "${FRAMEWORK_BRANCH:-}" ]; then update_pointer framework; fi
    if [ "$1" = "$tls" ]; then update_pointer tf-psa-crypto; fi
    git submodule status --recursive > "$out/$1.submodules"
    if grep -E '^[-+U]' "$out/$1.submodules"; then
        echo "Missing or mismatched submodule in $1" >&2
        exit 1
    fi
    version=$2
    shift 2
    # Only the explicit options below should reach each product's bump script.
    unset SO_CRYPTO SO_TLS SO_X509
    python3 framework/scripts/prepare_release.py --to-step version --release-version "$version" --release-date "$RELEASE_DATE" "$@"
}

# Keep the Crypto RC checked out until the Mbed TLS RC records its exact SHA.
(
    cd tf-psa-crypto
    set --
    if [ -n "${SO_CRYPTO:-}" ]; then set -- --so-crypto "$SO_CRYPTO"; fi
    prepare_rc "$crypto" "$TF_PSA_CRYPTO_VERSION" "$@"
)
set --
if [ -n "${SO_TLS:-}" ]; then set -- "$@" --so-tls "$SO_TLS"; fi
if [ -n "${SO_X509:-}" ]; then set -- "$@" --so-x509 "$SO_X509"; fi
prepare_rc "$tls" "$MBED_TLS_VERSION" "$@"

package_product() {
    product=$1
    base=$2
    rc="$product.$suffix"
    gen="$rc-genfiles"
    git checkout -b "$gen" "$rc"
    if [ "$product" = "$tls" ]; then update_pointer tf-psa-crypto; fi
    python3 framework/scripts/prepare_release.py --only-step genfiles
    python3 framework/scripts/make_generated_files.py --list > "$out/$product.generated"
    test -s "$out/$product.generated"
    while IFS= read -r file; do
        git cat-file -e "HEAD:$file"
    done < "$out/$product.generated"
    python3 framework/scripts/prepare_release.py --only-step archive --artifact-directory "$out"
    test -s "$out/$product.tar.bz2"
    (cd "$out" && sha256sum --check "$product.txt")

    # Import into a repository containing only the release-sync prerequisite.
    bundle="$out/$rc.bundle"
    git bundle create "$bundle" "^$base" "refs/heads/$rc" "refs/heads/$gen"
    check=$(mktemp -d)
    git init --quiet --bare "$check"
    git -C "$check" fetch --quiet --no-tags --depth=1 "$PWD" "$base"
    git -C "$check" bundle verify "$bundle"
    git -C "$check" fetch --quiet "$bundle" "refs/heads/$rc:refs/heads/$rc" "refs/heads/$gen:refs/heads/$gen"
    for branch in "$rc" "$gen"; do
        sha=$(git rev-parse "refs/heads/$branch")
        test "$sha" = "$(git -C "$check" rev-parse "refs/heads/$branch")"
        echo "$branch $sha" >> "$out/commits.txt"
    done
}

(cd tf-psa-crypto && package_product "$crypto" "$crypto_base")
package_product "$tls" "$tls_base"
cat "$out/commits.txt"
'''
}
