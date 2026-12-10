require 'spec_helper'

# exclusive_global_resources (legacy parity): at most one trial in
# dispatching/executing per resource name, across tasks and jobs. The demo
# job's two tasks share one lock; the e2e executor has four slots, so only
# the dispatcher keeps them apart. The scripts themselves fail when they
# find the lock file of the other trial.
feature 'Executor: Exclusive Global Resources' do
  include_context 'with live executor'

  scenario 'the two tasks sharing a resource run one after the other, both pass' do
    trigger_job 'Exclusive Global Resources Demo'
    job_url = job_detail_url('exclusive-resources')

    wait_for_job_badge job_url, 'passed', timeout_sec: 120

    show_all_tasks
    expect(page).to have_css '.badge', text: 'passed', minimum: 2

    tasks = database[:tasks].join(:jobs, id: :job_id).where(Sequel[:jobs][:key] => 'exclusive-resources')
                            .select(Sequel[:tasks][:id], :exclusive_global_resources).all
    expect(tasks.size).to eq 2
    tasks.each { |t| expect(t[:exclusive_global_resources].to_s).to eq '{/tmp/_cider-ci_some-global-resource.lock}' }

    trials = database[:trials].where(task_id: tasks.map { |t| t[:id] }).order(:dispatched_at).all
    expect(trials.size).to eq 2
    first, second = trials
    expect(second[:dispatched_at]).to be >= first[:finished_at]
  end

  scenario 'a pending task says which trial holds its resource' do
    # a foreign active trial holding the lock blocks the demo job's tasks
    other_job  = database[:jobs].insert(project_id: project_id, commit_id: head_commit, key: 'holder', name: 'holder', state: 'executing')
    other_task = database.fetch("INSERT INTO tasks (job_id, name, state, traits, load, spec, exclusive_global_resources)
                                 VALUES (?, 'hold', 'executing', '{}', 1.0, '{}'::jsonb, ARRAY['/tmp/_cider-ci_some-global-resource.lock'])
                                 RETURNING id", other_job).first[:id]
    database[:trials].insert(task_id: other_task, state: 'executing', dispatched_at: Time.now.utc)

    trigger_job 'Exclusive Global Resources Demo'
    sleep 6 # several executor syncs
    tasks = database[:tasks].join(:jobs, id: :job_id).where(Sequel[:jobs][:key] => 'exclusive-resources').select(Sequel[:tasks][:id], Sequel[:tasks][:state]).all
    expect(tasks.map { |t| t[:state] }).to eq %w[pending pending]
    expect(database[:trials].where(task_id: tasks.map { |t| t[:id] }).exclude(state: 'pending').count).to eq 0

    job_id = database[:jobs].where(key: 'exclusive-resources').get(:id)
    job_url = "/projects/#{project_id}/commits/#{head_commit}/jobs/#{job_id}"
    visit "#{job_url}/tasks/#{tasks.first[:id]}"
    expect(page).to have_css '.resource-holders', text: 'waiting for'
    expect(page).to have_css '.resource-holders', text: 'hold'

    # releasing the resource lets them run
    database[:trials].where(task_id: other_task).update(state: 'passed', finished_at: Time.now.utc)
    wait_for_job_badge job_url, 'passed', timeout_sec: 120
  end
end
