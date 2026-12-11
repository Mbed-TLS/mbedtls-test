/*
 *  Copyright (c) 2018-2021, Arm Limited, All Rights Reserved
 *  SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License"); you may
 *  not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 *  WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  This file is part of Mbed TLS (https://www.trustedfirmware.org/projects/mbed-tls/)
 */


import hudson.model.Cause
import hudson.model.Result
import hudson.triggers.TimerTrigger
import jenkins.model.CauseOfInterruption
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException

import org.mbed.tls.jenkins.BranchInfo

void run_tls_tests(Collection<BranchInfo> infos) {
    try {
        def jobs = [:]

        infos.each { info ->
            jobs << gen_jobs.gen_release_jobs(info, false)

            if (env.RUN_ABI_CHECK == 'true' && info.repo == env.TARGET_REPO) {
                jobs << gen_jobs.gen_abi_api_checking_job(info, 'ubuntu-18.04-amd64')
            }
        }

        jobs = common.wrap_report_errors(jobs)

        jobs.failFast = false
        analysis.record_inner_timestamps('main', 'run_pr_job') {
            parallel jobs
        }
    } catch (err) {
        def failed_names = infos.collectMany({ info -> info.failed_builds}).sort().join(" ")
        echo "Caught: ${err}"
        echo "Failed jobs: ${failed_names}"
        common.maybe_notify_github('FAILURE', "Failures: ${failed_names}")
        throw err
    }
}

/* main job */
void run_pr_job(boolean is_production, String tls_branches, String tf_psa_crypto_branches) {
    def (tls_split,    tf_psa_crypto_split) =
        [tls_branches, tf_psa_crypto_branches].collect({branches -> branches.split(',').findAll()})
    run_pr_job(is_production, tls_split, tf_psa_crypto_split)
}

void run_pr_job(boolean is_production, Collection<String> tls_branches, Collection<String> tf_psa_crypto_branches) {
    analysis.main_record_timestamps('run_pr_job') {
        if (is_production) {
            // Cancel in-flight jobs for the same PR when a new job is launched
            def buildNumber = env.BUILD_NUMBER as int
            if (buildNumber > 1)
                milestone(buildNumber - 1)
            /* If buildNumber > 1, the following statement aborts all builds
            * whose most-recently passed milestone was the previous milestone
            * passed by this job (buildNumber - 1).
            * After this, it checks to see if a later build has already passed
            * milestone(buildNumber), and if so aborts the current build as well.
            *
            * Because of the order of operations, each build is only responsible
            * for aborting the one directly before it, and itself if necessary.
            * Thus we don't have to iterate over all milestones 1 to buildNumber.
            */
            milestone(buildNumber)

            /* Discarding old builds has to be individually configured for each
            * branch in a multibranch pipeline, so do it from groovy.
            */
            properties([
                buildDiscarder(
                    logRotator(
                        numToKeepStr: '5'
                    )
                )
            ])
        }

        boolean is_merge_queue = env.BRANCH_NAME ==~ /gh-readonly-queue\/.*/

        if (!is_merge_queue && currentBuild.rawBuild.getCause(Cause.UserIdCause) == null) {
            if (!common.pr_author_has_write_access("$env.GITHUB_ORG/$env.GITHUB_REPO", env.CHANGE_ID as int)) {
                echo 'PR author not found on allowlist - not building'
                throw new FlowInterruptedException(Result.NOT_BUILT, new CauseOfInterruption[0])
            }
        }

        lock(label: 'mbedtls-build-slot', quantity: 1, priority: is_merge_queue ? 10 : 0) {
            List<BranchInfo> infos

            try {
                common.maybe_notify_github('PENDING', 'In progress')

                if (is_merge_queue) {
                    // Fake required checks that don't run in the merge queue
                    def skipped_checks = [
                        'DCO',
                        'docs/readthedocs.org:mbedtls-versioned',
                        'Travis CI - Pull Request',
                    ]
                    for (check in skipped_checks) {
                        common.maybe_notify_github('SUCCESS', 'Check passed on PR-head', check)
                    }
                }

                common.init_docker_images()

                stage('branch-info') {
                    infos = common.get_branch_information(tls_branches, tf_psa_crypto_branches)
                }

                stage('pre-test-checks') {
                    common.check_every_all_sh_component_will_be_run(infos)
                }
            } catch (err) {
                def description = 'Pre-test checks failed.'
                if (err.message?.startsWith('Pre-test checks')) {
                    description = err.message
                }
                common.maybe_notify_github('FAILURE', description)
                throw (err)
            }

            try {
                stage('tls-testing') {
                    run_tls_tests(infos)
                }
            } finally {
                stage('result-analysis') {
                    analysis.analyze_results(infos)
                }
            }
        }

        common.maybe_notify_github('SUCCESS', 'All tests passed')
    }
}

/* main job */
void run_job() {
    environ.set_pr_environment('mbedtls', true)
    run_pr_job(true, [env.BRANCH_NAME], [])
}

void run_framework_pr_job() {
    environ.set_pr_environment('mbedtls-framework', true)
    Map<String, List<String>> repos = [
        (env.MBED_TLS_REPO):      ['development', 'mbedtls-3.6', '?mbedtls-4.1'],
        (env.TF_PSA_CRYPTO_REPO): ['development', '?tf-psa-crypto-1.1']
    ]

    repos = (Map<String, List<String>>) repos.collectEntries { url, branches ->
        return [(url): branches.findResults({branch ->
            if (env.IS_RESTRICTED) {
                // Test with *-restricted branches instead
                branch += '-restricted'
            }

            // Only test branches marked with '?' if they are found in the repo
            if (branch.startsWith('?')) {
                // Remove leading '?'
                branch = branch[1..-1]
                if (resolveScm(
                    source: [
                        $class: 'GitSCMSource',
                        remote: url,
                        credentialsId: env.GIT_CREDENTIALS_ID,
                        traits: [gitBranchDiscovery()]
                    ],
                    targets: [branch],
                    ignoreErrors: true
                ) == null) {
                    return null
                }
            }

            return branch
        })]
    }

    run_pr_job(true, repos[env.MBED_TLS_REPO], repos[env.TF_PSA_CRYPTO_REPO])
}

void run_release_job(String tls_branches, String tf_psa_crypto_branches) {
    def (tls_split,    tf_psa_crypto_split) =
        [tls_branches, tf_psa_crypto_branches].collect({branches -> branches.split(',').findAll()})
    run_release_job(tls_split, tf_psa_crypto_split)
}

void run_release_job(Collection<String> tls_branches, Collection<String> tf_psa_crypto_branches) {
    analysis.main_record_timestamps('run_release_job') {
        List<BranchInfo> infos = []
        try {
            lock(label: 'mbedtls-build-slot', quantity: 1, priority: 5) {
                common.init_docker_images()

                stage('branch-info') {
                    infos = common.get_branch_information(tls_branches, tf_psa_crypto_branches)
                }
                try {
                    stage('tls-testing') {
                        def jobs = infos.collectEntries { info ->
                            return gen_jobs.gen_release_jobs(info)
                        }
                        jobs = common.wrap_report_errors(jobs)
                        jobs.failFast = false
                        analysis.record_inner_timestamps('main', 'run_release_job') {
                            parallel jobs
                        }
                    }
                }
                finally {
                    stage('result-analysis') {
                        analysis.analyze_results(infos)
                    }
                }
            }
        } finally {
            stage('email-report') {
                String type
                if (currentBuild.rawBuild.getCause(TimerTrigger.TimerTriggerCause) != null) {
                    type = 'nightly'
                } else {
                    type = 'release'
                }
                common.maybe_send_email("Mbed TLS $type tests", infos)
            }
        }
    }
}
