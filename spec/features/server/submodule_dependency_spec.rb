require 'spec_helper'
require 'timeout'

# depends_on entries qualified with `submodule: [...]` (legacy semantics):
#
#   job-submodule-dependent:
#     depends_on:
#       job-prerequisite_in_submodule_has_passed:
#         type: job
#         job_key: job-prerequisite
#         submodule: ['submodule']
#         states: [passed]
#
# is satisfied by a job `job-prerequisite` on the commit the parent's gitlink
# `submodule` points to (d841bd0 for the demo HEAD), in whichever project that
# commit was tested. leihs' good-to-merge jobs rely on this ("database merged
# to master"). Previously v6 treated every submodule dependency as unmet.
feature 'Submodule job dependencies' do

  SUBDEP_PROJECT_ID  = 'cider-ci-demo-project'
  SUBDEP_HEAD_COMMIT = 'eb15b2b3a521854ef2cb2cd8134fd3675f5053ec'
  SUBDEP_SUB_COMMIT  = 'd841bd004ba820c4f8d4568b5198904a7ec6c708' # gitlink "submodule"

  before :each do
    @admin = FactoryBot.create(:admin)
    set_session_cookie @admin
    database[:repositories].insert(id: SUBDEP_PROJECT_ID, name: 'Demo Project', git_url: 'local',
                                   branch_trigger_include_match: '^__none__$') # no auto-triggered demo jobs
    [SUBDEP_HEAD_COMMIT, SUBDEP_SUB_COMMIT].each do |c|
      database[:commits].insert_conflict.insert(id: c, tree_id: 'f' * 40, author_name: 'A', committer_name: 'A', subject: 'fixture')
    end
  end

  # A real branch of the demo repository whose head is SUBDEP_HEAD_COMMIT:
  # the server may fetch and update the project's branches at any time, and
  # that removes branch rows which are no git branches (a made-up branch
  # made these scenarios fail now and then).
  SUBDEP_BRANCH = 'v4'

  def allow_branch_trigger!
    database[:repositories].where(id: SUBDEP_PROJECT_ID).update(branch_trigger_include_match: "^#{SUBDEP_BRANCH}$")
    database[:branches].insert_conflict.insert(repository_id: SUBDEP_PROJECT_ID, name: SUBDEP_BRANCH,
                                               current_commit_id: SUBDEP_HEAD_COMMIT)
  end

  def insert_job!(commit_id, key, state)
    database[:jobs].insert(id: SecureRandom.uuid, project_id: SUBDEP_PROJECT_ID, commit_id: commit_id,
                           key: key, name: key, state: state)
  end

  def submodule_dependent_row
    find('tr', text: 'Jobs - Dependencies and Triggers - Submodule-Dependent')
  end

  scenario 'is unmet without a passed job on the submodule commit' do
    visit "/projects/#{SUBDEP_PROJECT_ID}/commits/#{SUBDEP_HEAD_COMMIT}/jobs"
    expect(submodule_dependent_row).not_to have_button('Run')
    expect(submodule_dependent_row).to have_content('Waiting for: job-prerequisite_in_submodule_has_passed')
  end

  def wait_for_dep_trigger
    sleep 25 # the dep-trigger daemon runs every 10 seconds
  end

  scenario 'is met by a passed job on the submodule commit; the job stays manual without a branch trigger' do
    insert_job!(SUBDEP_SUB_COMMIT, 'job-prerequisite', 'passed')
    # a job on the parent commit makes it "recently active" for the dep-trigger
    insert_job!(SUBDEP_HEAD_COMMIT, 'info', 'passed')

    # job-submodule-dependent's only trigger is run_when type branch; the
    # commit is no branch head, so depends_on alone must not create it
    wait_for_dep_trigger
    expect(database[:jobs].where(project_id: SUBDEP_PROJECT_ID, commit_id: SUBDEP_HEAD_COMMIT,
                                 key: 'job-submodule-dependent').count).to eq 0

    visit "/projects/#{SUBDEP_PROJECT_ID}/commits/#{SUBDEP_HEAD_COMMIT}/jobs"
    expect(submodule_dependent_row).to have_button('Run')
    expect(page).not_to have_content('Waiting for: job-prerequisite_in_submodule_has_passed')
  end

  scenario 'the dep-trigger creates the job once the commit heads a branch its run_when matches' do
    allow_branch_trigger!
    insert_job!(SUBDEP_SUB_COMMIT, 'job-prerequisite', 'passed')
    insert_job!(SUBDEP_HEAD_COMMIT, 'info', 'passed')

    Timeout.timeout(40) do
      sleep 1 until database[:jobs].where(project_id: SUBDEP_PROJECT_ID, commit_id: SUBDEP_HEAD_COMMIT,
                                          key: 'job-submodule-dependent').count == 1
    end
    visit "/projects/#{SUBDEP_PROJECT_ID}/commits/#{SUBDEP_HEAD_COMMIT}/jobs"
    expect(page).to have_content 'Recorded Jobs'
    expect(page).to have_css('tr', text: 'job-submodule-dependent')
  end

  scenario 'a job on the submodule commit wakes the parent commit, which has no job of its own' do
    allow_branch_trigger!
    # the parent's submodule tree as stored on a branch update, here with
    # the submodule commit nested one level down
    tree = [{ path: 'other', commit: 'a' * 40, resolved: true, submodules: [] },
            { path: 'outer', commit: 'b' * 40, resolved: true,
              submodules: [{ path: 'submodule', commit: SUBDEP_SUB_COMMIT, resolved: true, submodules: [] }] }]
    database.run(Sequel.lit(
      "INSERT INTO commit_submodule_resolutions (repository_id, commit_id, state, submodules, total) " \
      "VALUES (?, ?, 'resolved', ?::jsonb, 3)", SUBDEP_PROJECT_ID, SUBDEP_HEAD_COMMIT, tree.to_json))
    sleep 15 # nothing happens by itself
    expect(database[:jobs].where(commit_id: SUBDEP_HEAD_COMMIT, key: 'job-submodule-dependent').count).to eq 0

    insert_job!(SUBDEP_SUB_COMMIT, 'job-prerequisite', 'passed')
    Timeout.timeout(40) do
      sleep 1 until database[:jobs].where(project_id: SUBDEP_PROJECT_ID, commit_id: SUBDEP_HEAD_COMMIT,
                                          key: 'job-submodule-dependent').count == 1
    end
  end
end
