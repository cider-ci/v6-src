require 'spec_helper'

feature 'Project detail page' do

  before :each do
    @admin = FactoryBot.create(:admin)
    set_session_cookie @admin

    @project_id = 'demo-repo'
    database[:repositories].insert(
      id: @project_id,
      name: 'Demo Repository',
      git_url: 'https://example.test/demo.git'
    )

    @commit_id = 'a' * 40
    database[:commits].insert(
      id: @commit_id,
      tree_id: 'b' * 40,
      depth: 0,
      author_name: 'Alice',
      author_email: 'alice@example.test',
      committer_name: 'Alice',
      committer_email: 'alice@example.test',
      subject: 'Initial commit',
      body: ''
    )

    database[:branches].insert(
      repository_id: @project_id,
      name: 'main',
      current_commit_id: @commit_id
    )
  end

  scenario 'navigates from list to detail and renders project + branches' do
    visit '/projects/'
    click_on 'Demo Repository'

    expect(page).to have_current_path("/projects/#{@project_id}", ignore_query: true)

    expect(page).to have_content 'Demo Repository'
    expect(page).to have_content 'https://example.test/demo.git'
    expect(page).to have_content @project_id

    within('table.branches') do
      expect(page).to have_content 'main'
      expect(page).to have_content 'Initial commit'
      expect(page).to have_content @commit_id[0, 8]
    end
  end

  scenario 'unknown project id returns 404' do
    visit '/projects/does-not-exist'
    expect(page).to have_content 'Request ERROR 404'
  end

  scenario 'shows empty state when project has no branches' do
    database[:branches].where(repository_id: @project_id).delete
    visit "/projects/#{@project_id}"
    expect(page).to have_content 'No branches yet'
  end

  scenario 'admin sees the push webhook URL with a working copy button' do
    visit "/projects/#{@project_id}"
    token = database[:repositories].where(id: @project_id).get(:update_notification_token)
    expect(page).to have_content 'Push webhook URL'
    expect(page).to have_css('code', text: "/projects/#{@project_id}/push-notification/#{token}")

    # The button gives visible feedback after copying (clipboard contents are
    # not readable from the test browser without a permission prompt).
    find('button[title="Copy to clipboard"]').click
    expect(page).to have_content 'Copied'
    expect(page).not_to have_content('Copied', wait: 5)
  end

  scenario 'the push webhook accepts the path with the project id, and still the one without' do
    token = database[:repositories].where(id: @project_id).get(:update_notification_token)
    post = lambda do |path|
      uri = URI("#{http_base_url}#{path}")
      Net::HTTP.start(uri.host, uri.port) { |http| http.request(Net::HTTP::Post.new(uri)) }.code
    end
    expect(post.call("/projects/#{@project_id}/push-notification/#{token}")).to eq '202'
    expect(post.call("/projects/push-notification/#{token}")).to eq '202'
    # the token of another project, an unknown token, not a token
    expect(post.call("/projects/another-project/push-notification/#{token}")).to eq '404'
    expect(post.call("/projects/#{@project_id}/push-notification/#{SecureRandom.uuid}")).to eq '404'
    expect(post.call("/projects/#{@project_id}/push-notification/nonsense")).to eq '404'
  end

  scenario 'admin can edit project settings' do
    visit "/projects/#{@project_id}"
    click_on 'Edit'

    fill_in 'Name', with: 'Renamed Project'
    click_button 'Save'

    expect(page).to have_content 'Renamed Project'
    expect(page).not_to have_content 'Demo Repository'
  end

  scenario 'the reload button and the periodic reload show new data without a page reload' do
    visit "/projects/#{@project_id}"
    expect(page).to have_text 'Initial commit'
    page.execute_script 'window.__no_page_reload = true'

    new_commit = 'c' * 40
    database[:commits].insert(
      id: new_commit, tree_id: 'd' * 40, depth: 1,
      author_name: 'Alice', author_email: 'alice@example.test',
      committer_name: 'Alice', committer_email: 'alice@example.test',
      subject: 'Second commit', body: '')
    database[:branches].insert(repository_id: @project_id, name: 'feature',
                               current_commit_id: new_commit)

    find('button.reload').click
    expect(page).to have_text 'Second commit'

    database[:branches].insert(repository_id: @project_id, name: 'third',
                               current_commit_id: new_commit)
    expect(page).to have_text 'third', wait: 20

    expect(page.evaluate_script('window.__no_page_reload')).to be true
  end

end
