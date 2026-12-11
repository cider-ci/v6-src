require 'spec_helper'
require 'json'
require 'securerandom'
require 'digest'
require 'timeout'

# An executor with accepted SSH signing keys verifies the signature of the
# checked out commit itself (ssh-keygen -Y verify), before any script runs;
# the server only dispatches commits it verified against one of the keys.
feature 'Executor accepted SSH signing keys' do

  let(:project_id) { "ssh-exec-#{SecureRandom.hex(4)}" }
  let(:trait)      { "ssh-test-#{SecureRandom.hex(4)}" }

  before :each do
    @admin = FactoryBot.create(:admin)
    set_session_cookie @admin
    create_ssh_signed_repo(email: 'signer@cider-ci.example')
    # the server verifies the commit with this global key, so it dispatches
    database[:ssh_signing_keys].insert(fingerprint: @ssh_fingerprint, name: 'Signer', key_type: 'ssh-ed25519',
                                       public_key: @ssh_public_key.split[0, 2].join(' '))
    database[:repositories].insert(id: project_id, name: 'SSH exec', git_url: @git_url,
                                   branch_trigger_include_match: '^__none__$')
    reload_server_repository_state
    @commit = wait_until(30) do
      database[:commits].join(:branches, current_commit_id: :id)
        .where(Sequel[:branches][:repository_id] => project_id)
        .select(Sequel[:commits][:id], Sequel[:commits][:signature_fingerprint]).first
    end
    expect(@commit[:signature_fingerprint]).to eq @ssh_fingerprint
  end

  after :each do
    stop_executor
    remove_ssh_signed_repo
    FileUtils.rm_rf(@other_key_dir) if @other_key_dir
  end

  def other_key
    @other_key_dir = Dir.mktmpdir('cis-o-', '/tmp')
    system('ssh-keygen', '-q', '-t', 'ed25519', '-N', '', '-C', 'other', '-f', "#{@other_key_dir}/key",
           out: File::NULL, err: File::NULL)
    [File.read("#{@other_key_dir}/key.pub").strip, `ssh-keygen -lf #{@other_key_dir}/key.pub`.split[1]]
  end

  def start_executor(ssh_keys: [], gpg_keys: [])
    @executor_token = SecureRandom.hex(32)
    database[:executors].insert(
      name: "ssh-executor-#{SecureRandom.hex(4)}", token_hash: Digest::SHA256.hexdigest(@executor_token),
      token_part: @executor_token[0, 8], enabled: true)
    log_dir = PROJECT_DIR.join('tmp/executor-logs')
    FileUtils.mkdir_p(log_dir)
    @executor_log_path = log_dir.join("executor-#{SecureRandom.hex(6)}.log").to_s
    @executor_pid = Process.spawn(
      { 'CIDER_CI_EXECUTOR_TOKEN' => @executor_token,
        'CIDER_CI_EXECUTOR_VERIFY_ORIGIN' => 'false',
        'CIDER_CI_EXECUTOR_ACCEPTED_REPOSITORIES' => '["^.*$"]',
        'CIDER_CI_EXECUTOR_ACCEPTED_GPG_KEYS' => gpg_keys.to_json,
        'CIDER_CI_EXECUTOR_ACCEPTED_SSH_SIGNING_KEYS' => ssh_keys.to_json,
        'CIDER_CI_SERVER_URL' => http_base_url,
        'CIDER_CI_EXECUTOR_TRAITS' => trait },
      PROJECT_DIR.join('bin/executor-run').to_s,
      out: @executor_log_path, err: @executor_log_path)
    Timeout.timeout(40) do
      sleep 0.5 until File.read(@executor_log_path).include?('Executor sync loop starting')
    end
  end

  def stop_executor
    return unless @executor_pid
    Process.kill('TERM', @executor_pid) rescue nil
    Process.wait(@executor_pid) rescue nil
  end

  def insert_trial!
    job_id = database[:jobs].insert(id: SecureRandom.uuid, project_id: project_id, commit_id: @commit[:id],
                                    key: 'ssh-check', name: 'SSH Check', state: 'pending')
    task_id = database[:tasks].insert(id: SecureRandom.uuid, job_id: job_id, name: 'ssh-check',
                                      state: 'pending', load: 1.0)
    spec_json = { name: 'ssh-check', load: 1.0, traits: [trait],
                  scripts: { 'main' => { timeout: '30 Seconds', body: "#!/usr/bin/env bash\ngit rev-parse HEAD\n" } } }.to_json
    database.run(Sequel.lit('UPDATE tasks SET spec = ?::jsonb, traits = ?::text[] WHERE id = ?',
                            spec_json, "{#{trait}}", task_id))
    @job_id = job_id
    database[:trials].insert(id: SecureRandom.uuid, task_id: task_id, state: 'pending')
  end

  def wait_for_terminal_state(trial_id)
    wait_until(90) do
      state = database[:trials][id: trial_id][:state]
      state if %w[passed failed defective aborted].include?(state)
    end
  end

  def executor_row
    database[:executors].where(token_part: @executor_token[0, 8]).first
  end

  scenario 'a commit signed with an accepted SSH key is dispatched and runs' do
    start_executor(ssh_keys: [@ssh_public_key])
    trial_id = insert_trial!
    expect(wait_for_terminal_state(trial_id)).to eq 'passed'
    expect(File.read(@executor_log_path)).not_to include 'not signed with an accepted key'
  end

  scenario 'a commit signed with another SSH key is not dispatched; forced onto the executor it fails before any script' do
    other_public_key, other_fingerprint = other_key
    start_executor(ssh_keys: [other_public_key])
    trial_id = insert_trial!
    wait_until(20) { JSON.parse(executor_row[:accepted_gpg_keys].to_s).length == 1 }
    sleep 5 # several syncs
    expect(database[:trials][id: trial_id][:state]).to eq 'pending'

    # the server is made to claim the commit was verified by the executor's key
    database[:commits].where(id: @commit[:id]).update(signature_fingerprint: other_fingerprint)
    expect(wait_for_terminal_state(trial_id)).to eq 'failed'
    trial = database[:trials][id: trial_id]
    expect(trial[:error]).to include 'not signed with an accepted key'
    expect(trial[:error]).to include "signed with the SSH key #{@ssh_fingerprint}, not accepted here"
    expect(database[:trial_attachments].where(trial_id: trial_id).count).to eq 0
  end

  scenario 'an executor with only GPG keys does not run an SSH-signed commit' do
    start_executor(gpg_keys: [STATIC_GPG_KEY])
    trial_id = insert_trial!
    wait_until(20) { JSON.parse(executor_row[:accepted_gpg_keys].to_s).length == 1 }
    sleep 5
    expect(database[:trials][id: trial_id][:state]).to eq 'pending'
  end

  scenario 'the executor page lists the SSH key with type, fingerprint and owner, and the OpenSSH version' do
    other_public_key, other_fingerprint = other_key
    start_executor(ssh_keys: [@ssh_public_key, other_public_key])
    executor = wait_until(20) do
      e = executor_row
      e if JSON.parse(e[:accepted_gpg_keys].to_s).length == 2 && e[:openssh_version]
    end
    visit "/executors/#{executor[:id]}"
    within('.accepted-gpg-keys') do
      expect(page).to have_css 'tr.ssh-key', text: 'Signer'
      expect(page).to have_css 'tr.ssh-key', text: 'SSH ssh-ed25519'
      expect(page).to have_content @ssh_fingerprint
      expect(page).to have_content 'global key'
      expect(page).to have_css 'tr.ssh-key', text: other_fingerprint
      expect(page).to have_content 'unknown to the server'
      expect(page).to have_css '.openssh-version', text: /OpenSSH \d+\.\d+/
    end

    trial_id = insert_trial!
    expect(wait_for_terminal_state(trial_id)).to eq 'passed'
    visit "/projects/#{project_id}/commits/#{@commit[:id]}/jobs/#{@job_id}"
    within('.commit-signature') do
      expect(page).to have_content 'signed with an SSH key by'
      expect(page).to have_content @ssh_fingerprint
      click_on 'Match executors'
    end
    expect(page).to have_content executor[:name]
  end
end
