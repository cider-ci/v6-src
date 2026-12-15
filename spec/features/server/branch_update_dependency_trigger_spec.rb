require 'spec_helper'
require 'securerandom'
require 'tmpdir'
require 'fileutils'

# A job with depends_on is not created by the push trigger but by the
# dependency trigger. That one has to run on a branch update too: a commit
# whose only job is of this kind has no job the dependency daemon would find
# it by (leihs deploy's `merged-to-master`, the only job of that project).
feature 'Branch update triggers a job with a branch dependency' do

  let(:project_id) { "branch-update-dep-#{SecureRandom.hex(4)}" }

  CONFIG = <<~YAML
    jobs:
      merged-to-master:
        name: Merged to master
        depends_on:
          master branch matches:
            type: branch
            include_match: ^master$
        run_when:
          master branch matches:
            type: branch
            include_match: ^master$
        task: exit 0
  YAML

  def git(*args, dir: @work_dir)
    system({ 'GIT_CONFIG_GLOBAL' => '/dev/null', 'GIT_CONFIG_SYSTEM' => '/dev/null' },
           'git', '-c', 'user.email=ci@cider-ci.example', '-c', 'user.name=CI', '-c', 'init.defaultBranch=master',
           *args, chdir: dir, out: File::NULL, err: File::NULL) or raise "git #{args.join(' ')} failed"
  end

  def fetch_and_wait
    visit "/projects/#{project_id}"
    find('button', text: /Fetch/).click
    yield
  end

  def jobs
    database[:jobs].where(project_id: project_id, key: 'merged-to-master')
  end

  before :each do
    @admin = FactoryBot.create(:admin)
    set_session_cookie @admin
    @work_dir = Dir.mktmpdir('cibud-w-', '/tmp')
    @bare_dir = Dir.mktmpdir('cibud-b-', '/tmp')
    git('init', '-q', '--bare', dir: @bare_dir)
    git('init', '-q')
    File.write(File.join(@work_dir, 'README.md'), 'first')
    git('add', '.'); git('commit', '-q', '-m', 'first, without configuration')
    git('push', '-q', @bare_dir, 'master')
    File.write(File.join(@work_dir, 'cider-ci.yml'), CONFIG)
    git('add', '.'); git('commit', '-q', '-m', 'the merged-to-master job')
    git('push', '-q', @bare_dir, 'master:feature')
    @commit_id = `git -C #{@work_dir} rev-parse HEAD`.strip
    database[:repositories].insert(id: project_id, name: 'Branch update dependency test',
                                   git_url: "file://#{@bare_dir}", branch_trigger_include_match: '^.+$')
    reload_server_repository_state
    sleep 1
  end

  after :each do
    [@work_dir, @bare_dir].each { |dir| FileUtils.rm_rf(dir) }
  end

  scenario 'the job is created when master moves to a commit already known from another branch' do
    fetch_and_wait do
      wait_until(30) { database[:branches].where(repository_id: project_id, name: 'feature', current_commit_id: @commit_id).first }
    end
    sleep 3
    expect(jobs.count).to eq 0 # feature is not master

    git('push', '-q', @bare_dir, 'master')
    fetch_and_wait do
      wait_until(30) { database[:branches].where(repository_id: project_id, name: 'master', current_commit_id: @commit_id).first }
    end
    wait_until(20) { jobs.count == 1 }
    expect(jobs.first[:commit_id]).to eq @commit_id
    sleep 3
    expect(jobs.count).to eq 1
  end
end
