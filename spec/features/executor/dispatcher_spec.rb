require 'spec_helper'
require 'net/http'
require 'digest'
require 'json'
require 'securerandom'

feature 'Dispatcher' do

  let(:token)      { "test-executor-#{SecureRandom.hex(8)}" }
  let(:token_hash) { Digest::SHA256.hexdigest(token) }
  let(:project_id) { "dispatcher-#{SecureRandom.hex(4)}" }
  let(:commit_id)  { 'a' * 40 }

  before :each do
    database[:repositories].insert(
      id:      project_id,
      git_url: 'file:///dev/null',
      name:    'Dispatch Test'
    )
  end

  def executor_sync(tok, available_load: 4.0, max_load: nil, accepted_repositories: nil, accepted_gpg_keys: nil)
    uri = URI("#{http_base_url}/executor/sync")
    req = Net::HTTP::Post.new(uri)
    req['Authorization'] = "Bearer #{tok}"
    req['Content-Type']  = 'application/json'
    req['Accept']        = 'application/json'
    payload = { available_load: available_load }
    payload[:max_load] = max_load if max_load
    payload[:accepted_repositories] = accepted_repositories if accepted_repositories
    payload[:accepted_gpg_keys] = accepted_gpg_keys if accepted_gpg_keys
    req.body             = payload.to_json
    res = Net::HTTP.start(uri.hostname, uri.port) { |h| h.request(req) }
    body = JSON.parse(res.body) rescue res.body
    [res.code.to_i, body]
  end

  def seed_executor(traits: [], max_load: 4.0)
    traits_literal = "{#{traits.join(',')}}"
    database.fetch(
      "INSERT INTO executors (name, token_hash, token_part, max_load, traits)
       VALUES (?, ?, ?, ?, CAST(? AS text[]))
       RETURNING id",
      "test-executor-#{SecureRandom.hex(4)}",
      token_hash,
      token[0..7],
      max_load,
      traits_literal
    ).first
  end

  def seed_pending_trial(task_traits: [], load: 1.0, job_key: SecureRandom.hex(4))
    job_id = database[:jobs].insert(
      project_id: project_id,
      commit_id:  commit_id,
      key:        job_key,
      state:      'pending',
      name:       'test job'
    )
    traits_literal = "{#{task_traits.join(',')}}"
    task_id = database.fetch(
      "INSERT INTO tasks (job_id, name, state, traits, load)
       VALUES (?, 'test task', 'pending', CAST(? AS text[]), ?)
       RETURNING id",
      job_id, traits_literal, load
    ).first[:id]
    database[:trials].insert(task_id: task_id, state: 'pending')
    task_id
  end

  scenario 'dispatches trials whose task traits are a subset of executor traits' do
    seed_executor(traits: ['Bash', 'Ruby'])
    seed_pending_trial(task_traits: ['Bash'])
    seed_pending_trial(task_traits: ['Python'])

    status, body = executor_sync(token)

    expect(status).to eq 200
    expect(body['trials_to_execute'].length).to eq 1
    expect(database[:trials].where(state: 'dispatching').count).to eq 1
    expect(database[:trials].where(state: 'pending').count).to eq 1
  end

  scenario 'the sync records the max load the executor reports' do
    seed_executor(max_load: 4.0)

    executor_sync(token, max_load: 1.0)
    expect(database[:executors].where(token_hash: token_hash).first[:max_load]).to eq 1.0

    executor_sync(token)
    expect(database[:executors].where(token_hash: token_hash).first[:max_load]).to eq 1.0
  end

  context 'accepted repositories' do
    def stored_accepted_repositories
      JSON.parse(database.fetch('SELECT accepted_repositories::text AS a FROM executors').first[:a])
    end

    def dispatched_count(accepted_repositories, job_key: SecureRandom.hex(4))
      seed_executor
      seed_pending_trial(job_key: job_key)
      _, body = executor_sync(token, accepted_repositories: accepted_repositories)
      body['trials_to_execute'].length
    end

    def redispatched_count(accepted_repositories)
      database[:trials].update(state: 'pending', executor_id: nil)
      _, body = executor_sync(token, accepted_repositories: accepted_repositories)
      body['trials_to_execute'].length
    end

    scenario 'an executor that does not report them accepts all repositories' do
      expect(dispatched_count(nil)).to eq 1
      expect(stored_accepted_repositories).to eq [{ 'url' => '^.*$' }]
    end

    scenario 'a trial of a repository that does not match is not dispatched' do
      expect(dispatched_count([{ url: '^https://github\\.com/.+$' }, { url: 'file:///other' }])).to eq 0
      expect(database[:trials].where(state: 'pending').count).to eq 1
    end

    scenario 'an exact url matches' do
      expect(dispatched_count([{ url: 'file:///dev/null' }])).to eq 1
    end

    scenario 'a ^...$ regex matches' do
      expect(dispatched_count([{ url: '^file:///dev/.+$' }])).to eq 1
    end

    scenario 'a plain string entry is a url pattern' do
      expect(dispatched_count(['file:///dev/null'])).to eq 1
      expect(stored_accepted_repositories).to eq [{ 'url' => 'file:///dev/null' }]
    end

    scenario 'an invalid regex does not break dispatching' do
      expect(dispatched_count([{ url: '^file:///(dev$' }, { url: 'file:///dev/null' }])).to eq 1
    end

    scenario 'an empty list accepts nothing' do
      expect(dispatched_count([])).to eq 0
    end

    scenario 'entries with commas, braces and quotes are stored unchanged' do
      entries = [{ 'url' => '^file:///d{1,3}ev/.+$' },
                 { 'url' => 'https://x/"quoted"', 'branches' => ['^a,b$'] }]
      dispatched_count(entries)
      expect(stored_accepted_repositories).to eq entries
    end

    context 'restricted to branches (the commit must be the head of a matching branch)' do
      let(:older_commit) { 'c' * 40 }
      let(:master_only) { [{ url: 'file:///dev/null', branches: ['^master$'] }] }

      before :each do
        [commit_id, older_commit].each do |id|
          database[:commits].insert(id: id, tree_id: 'b' * 40, subject: id[0], author_name: 'A', committer_name: 'A')
        end
      end

      def branch!(name, head)
        database[:branches].insert(repository_id: project_id, name: name, current_commit_id: head)
      end

      scenario 'the head of a matching branch is dispatched' do
        branch!('master', commit_id)
        expect(dispatched_count(master_only)).to eq 1
      end

      scenario 'the head of another branch only is not dispatched' do
        branch!('beta', commit_id)
        branch!('master', older_commit)
        expect(dispatched_count(master_only)).to eq 0
      end

      scenario 'a commit that a matching branch has moved past is not dispatched' do
        branch!('master', older_commit)
        database[:branches_commits].insert(branch_id: database[:branches].first[:id], commit_id: commit_id)
        expect(dispatched_count(master_only)).to eq 0
      end

      scenario 'a branch list and an exact branch name work, as does a second entry without branches' do
        branch!('release/1.0', commit_id)
        expect(dispatched_count([{ url: 'file:///dev/null', branches: ['^master$', '^release/.+$'] }])).to eq 1
        database[:trials].update(state: 'pending', executor_id: nil)
        _, body = executor_sync(token, accepted_repositories: [{ url: 'file:///dev/null', branches: 'release/1.0' }])
        expect(body['trials_to_execute'].length).to eq 1
        database[:trials].update(state: 'pending', executor_id: nil)
        _, body = executor_sync(token, accepted_repositories: [{ url: 'file:///dev/null', branches: ['^master$'] },
                                                              { url: '^file:.+$' }])
        expect(body['trials_to_execute'].length).to eq 1
      end
    end

    # jobs is a soft restriction (routing only, renaming the job circumvents it)
    context 'restricted to jobs (matching the job key)' do
      scenario 'a matching job key is dispatched and sent to the executor' do
        expect(dispatched_count([{ url: 'file:///dev/null', jobs: ['^deploy_dev.*$'] }],
                                job_key: 'deploy_dev_a')).to eq 1
        database[:trials].update(state: 'pending', executor_id: nil)
        _, body = executor_sync(token, accepted_repositories: [{ url: 'file:///dev/null', jobs: 'deploy_dev_a' }])
        expect(body['trials_to_execute'].first['job_key']).to eq 'deploy_dev_a'
        expect(stored_accepted_repositories).to eq [{ 'url' => 'file:///dev/null', 'jobs' => ['deploy_dev_a'] }]
      end

      scenario 'another job key is not dispatched' do
        expect(dispatched_count([{ url: 'file:///dev/null', jobs: ['^deploy_staging$'] }],
                                job_key: 'deploy_staging_no_restore')).to eq 0
        expect(redispatched_count([{ url: 'file:///dev/null', jobs: ['^deploy_staging$'] },
                                   { url: 'file:///dev/null', jobs: ['^test.*$'] }])).to eq 0
        expect(redispatched_count([{ url: 'file:///dev/null', jobs: ['^deploy_staging$'] },
                                   { url: 'file:///dev/null' }])).to eq 1
      end

      context 'combined with branches' do
        let(:older_commit) { 'c' * 40 }
        let(:entries) do
          [{ url: 'file:///dev/null', jobs: ['^test.*$'] },
           { url: 'file:///dev/null', branches: ['^master$'], jobs: ['^deploy_staging$'] }]
        end

        before :each do
          [commit_id, older_commit].each do |id|
            database[:commits].insert(id: id, tree_id: 'b' * 40, subject: id[0], author_name: 'A', committer_name: 'A')
          end
        end

        scenario 'the deploy job is dispatched for the head of master' do
          database[:branches].insert(repository_id: project_id, name: 'master', current_commit_id: commit_id)
          expect(dispatched_count(entries, job_key: 'deploy_staging')).to eq 1
        end

        scenario 'an entry for other jobs does not relax the branch restriction of the deploy job' do
          database[:branches].insert(repository_id: project_id, name: 'beta', current_commit_id: commit_id)
          database[:branches].insert(repository_id: project_id, name: 'master', current_commit_id: older_commit)
          expect(dispatched_count(entries, job_key: 'deploy_staging')).to eq 0
          expect(redispatched_count(entries.reverse)).to eq 0
        end

        scenario 'other jobs matching the job pattern of the unrestricted entry are dispatched' do
          database[:branches].insert(repository_id: project_id, name: 'beta', current_commit_id: commit_id)
          expect(dispatched_count(entries, job_key: 'test-deploy')).to eq 1
        end
      end
    end
  end

  scenario 'skips trials whose task load exceeds available_load' do
    seed_executor(traits: ['Bash'])
    seed_pending_trial(task_traits: ['Bash'], load: 5.0)

    status, body = executor_sync(token, available_load: 3.0)

    expect(status).to eq 200
    expect(body['trials_to_execute'].length).to eq 0
    expect(database[:trials].where(state: 'pending').count).to eq 1
  end

  scenario 'tasks with empty traits are dispatched to all executors' do
    seed_executor(traits: ['Bash'])
    seed_pending_trial(task_traits: [])

    status, body = executor_sync(token)

    expect(status).to eq 200
    expect(body['trials_to_execute'].length).to eq 1
    expect(database[:trials].where(state: 'dispatching').count).to eq 1
  end

  scenario 'updates last_seen_at on sync' do
    seed_executor(traits: [])

    executor_sync(token)

    executor = database[:executors].where(token_hash: token_hash).first
    expect(executor[:last_seen_at]).not_to be_nil
  end

  scenario 'returns 401 for invalid token' do
    seed_executor(traits: [])
    status, _body = executor_sync('not-a-valid-token')
    expect(status).to eq 401
  end

  scenario 'updates executor traits on sync' do
    seed_executor(traits: [])

    uri = URI("#{http_base_url}/executor/sync")
    req = Net::HTTP::Post.new(uri)
    req['Authorization'] = "Bearer #{token}"
    req['Content-Type']  = 'application/json'
    req['Accept']        = 'application/json'
    req.body             = { available_load: 4.0, traits: ['Ruby', 'Bash'] }.to_json
    Net::HTTP.start(uri.hostname, uri.port) { |h| h.request(req) }

    executor = database[:executors].where(token_hash: token_hash).first
    expect(executor[:traits]).to include('ruby', 'bash')
  end

  scenario 'dispatch_storm_delay_seconds blocks re-dispatch within the delay window' do
    seed_executor(traits: [])

    # A task with a 60-second re-dispatch delay
    job_id = database[:jobs].insert(
      project_id: project_id, commit_id: commit_id,
      key: SecureRandom.hex(4), state: 'pending', name: 'storm delay job'
    )
    task_id = database.fetch(
      "INSERT INTO tasks (job_id, name, state, traits, load, spec)
       VALUES (?, 'storm task', 'pending', '{}', 1.0, '{\"dispatch_storm_delay_seconds\": 60}'::jsonb)
       RETURNING id",
      job_id
    ).first[:id]
    # Existing trial dispatched just now (within the delay window)
    database[:trials].insert(task_id: task_id, state: 'dispatching',
                              dispatched_at: Time.now.utc)
    # New pending trial for the same task — should be held back
    database[:trials].insert(task_id: task_id, state: 'pending')

    status, body = executor_sync(token)

    expect(status).to eq 200
    expect(body['trials_to_execute']).to be_empty
  end

  scenario 'dispatch_storm_delay_seconds allows dispatch after the delay has elapsed' do
    seed_executor(traits: [])

    job_id = database[:jobs].insert(
      project_id: project_id, commit_id: commit_id,
      key: SecureRandom.hex(4), state: 'pending', name: 'storm delay elapsed job'
    )
    task_id = database.fetch(
      "INSERT INTO tasks (job_id, name, state, traits, load, spec)
       VALUES (?, 'storm task', 'pending', '{}', 1.0, '{\"dispatch_storm_delay_seconds\": 60}'::jsonb)
       RETURNING id",
      job_id
    ).first[:id]
    # Existing trial dispatched 2 minutes ago (outside the delay window)
    database[:trials].insert(task_id: task_id, state: 'dispatching',
                              dispatched_at: Time.now.utc - 120)
    database[:trials].insert(task_id: task_id, state: 'pending')

    status, body = executor_sync(token)

    expect(status).to eq 200
    expect(body['trials_to_execute'].length).to eq 1
  end


  # the server dispatches by the commit's verified signature_fingerprint;
  # the executor verifies the signature itself as well (executor specs)
  context 'accepted GPG keys' do
    let(:primary) { 'A' * 40 }
    let(:subkey)  { 'B' * 40 }
    let(:one_key) { [{ fingerprint: primary, fingerprints: [primary, subkey], key_id: 'K', user_ids: ['T <t@example.org>'] }] }

    def stored_accepted_gpg_keys
      JSON.parse(database.fetch('SELECT accepted_gpg_keys::text AS a FROM executors').first[:a])
    end

    def dispatched_count(accepted_gpg_keys, signature_fingerprint: nil)
      database[:commits].insert(id: commit_id, tree_id: 'b' * 40, subject: 'x', author_name: 'A',
                                committer_name: 'A', signature: 'sig', signature_fingerprint: signature_fingerprint)
      seed_executor
      seed_pending_trial
      _, body = executor_sync(token, accepted_gpg_keys: accepted_gpg_keys)
      body['trials_to_execute'].length
    end

    scenario 'no keys: any commit is dispatched, the keys are stored' do
      expect(dispatched_count([])).to eq 1
      expect(stored_accepted_gpg_keys).to eq []
    end

    scenario 'a commit verified by the primary key or a subkey is dispatched' do
      expect(dispatched_count(one_key, signature_fingerprint: subkey.downcase)).to eq 1
      expect(stored_accepted_gpg_keys.first['fingerprints']).to eq [primary, subkey]
      database[:trials].update(state: 'pending', executor_id: nil)
      database[:commits].update(signature_fingerprint: primary)
      _, body = executor_sync(token, accepted_gpg_keys: one_key)
      expect(body['trials_to_execute'].length).to eq 1
    end

    scenario 'a commit verified by another key is not dispatched' do
      expect(dispatched_count(one_key, signature_fingerprint: 'C' * 40)).to eq 0
      expect(database[:trials].where(state: 'pending').count).to eq 1
    end

    scenario 'an unsigned or unverified commit is not dispatched' do
      expect(dispatched_count(one_key, signature_fingerprint: nil)).to eq 0
    end

    # SSH entries ride in the same list; their SHA256 fingerprints are
    # base64 and must not be upper-cased like the hex GPG ones
    scenario 'a commit verified by an accepted SSH key is dispatched, case sensitively' do
      ssh_fp  = 'SHA256:LRxWkvyjEocCbc06tZZRNs67vCFUg1NTk5jnwPwOTrw'
      ssh_key = [{ type: 'ssh', fingerprint: ssh_fp, fingerprints: [ssh_fp], key_type: 'ssh-ed25519', comment: 'c' }]
      expect(dispatched_count(one_key + ssh_key, signature_fingerprint: ssh_fp)).to eq 1
      stored = stored_accepted_gpg_keys
      expect(stored.last).to include('type' => 'ssh', 'fingerprint' => ssh_fp, 'fingerprints' => [ssh_fp])
      expect(stored.first['fingerprints']).to eq [primary, subkey]

      database[:trials].update(state: 'pending', executor_id: nil)
      database[:commits].update(signature_fingerprint: ssh_fp.swapcase)
      _, body = executor_sync(token, accepted_gpg_keys: one_key + ssh_key)
      expect(body['trials_to_execute'].length).to eq 0

      # an executor with GPG keys only does not get the SSH-signed commit
      database[:commits].update(signature_fingerprint: ssh_fp)
      _, body = executor_sync(token, accepted_gpg_keys: one_key)
      expect(body['trials_to_execute'].length).to eq 0
    end

    scenario 'a trial without a commit row is only dispatched to executors without keys' do
      seed_executor
      seed_pending_trial
      _, body = executor_sync(token, accepted_gpg_keys: one_key)
      expect(body['trials_to_execute'].length).to eq 0
      _, body = executor_sync(token, accepted_gpg_keys: [])
      expect(body['trials_to_execute'].length).to eq 1
    end

    scenario 'an entry without fingerprints (a key the executor could not parse) accepts nothing' do
      expect(dispatched_count([{ error: 'cannot parse the key' }], signature_fingerprint: primary)).to eq 0
      expect(stored_accepted_gpg_keys).to eq [{ 'fingerprints' => [], 'error' => 'cannot parse the key' }]
    end

    scenario 'an executor that does not report keys keeps the stored ones' do
      expect(dispatched_count(one_key, signature_fingerprint: 'C' * 40)).to eq 0
      database[:trials].update(state: 'pending', executor_id: nil)
      _, body = executor_sync(token)
      expect(body['trials_to_execute'].length).to eq 0
      expect(stored_accepted_gpg_keys.length).to eq 1
    end
  end
end
