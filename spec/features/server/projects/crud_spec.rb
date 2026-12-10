require 'git'
require 'fileutils'
require 'spec_helper'


feature 'Projects' do

  context 'As an admin user' do
    include_context :signed_in_as_an_admin

    scenario 'can create a project' do
      visit '/'
      click_on 'Projects'
      click_on 'New Project'
      # not 'cider-ci-demo-project': creating a project clears its directory,
      # and that id is the fixture bare repository other specs read
      fill_in 'id', with: 'created-project'
      fill_in 'name', with: 'Created Project'
      fill_in 'git_url', with: 'https://github.com/cider-ci/cider-ci_demo-project-bash.git'
      click_on 'Create'
      expect(page).to have_current_path('/projects/created-project', ignore_query: true)
      visit '/projects/'
      wait_until(10) { tr_project('created-project') }
    end

    scenario 'refuses a project id that is not a slug (it ends up in URLs)' do
      click_on 'Projects'
      click_on 'New Project'
      fill_in 'id', with: 'Madek Exporter'
      fill_in 'name', with: 'madek_exporter'
      fill_in 'git_url', with: 'https://github.com/Madek/madek-exporter'
      click_on 'Create'
      # the browser's pattern check keeps the form on the page
      expect(page).to have_current_path('/projects/new', ignore_query: true)
      expect(database[:repositories].count).to eq 0

      # and the server refuses it too, past the browser
      require 'net/http'
      uri = URI("#{http_base_url}/projects/")
      req = Net::HTTP::Post.new(uri)
      req['Accept'] = 'application/json'
      req['Content-Type'] = 'application/json'
      req['Cookie'] = "cider-ci-session=#{@admin.session_token}"
      req.body = { id: 'Madek Exporter', name: 'madek_exporter', git_url: 'https://github.com/Madek/madek-exporter' }.to_json
      res = Net::HTTP.start(uri.host, uri.port) { |http| http.request(req) }
      expect(res.code).to eq '422'
      expect(res.body).to match(/lowercase letters/)
      expect(database[:repositories].count).to eq 0
    end

    scenario 'deleting a project removes its repository on disk; a stale directory does not seed a new project' do
      # the bare repository of a deleted project must not live on: a new
      # project with the same id would inherit its objects (Functional,
      # 2026-12-09: a private repository's objects in a public project's store)
      fixture = Pathname.new(__FILE__).join('../../../../fixtures/trigger-filter-repo.git').realdirpath
      repo_dir = PROJECT_DIR.join('data/repositories/reused-id')
      database[:repositories].insert(id: 'reused-id', name: 'Reused', git_url: "file://#{fixture}",
                                     branch_trigger_include_match: '^__none__$')
      reload_server_repository_state
      sleep 1
      visit '/projects/reused-id'
      find('button', text: /Fetch/).click
      wait_until(30) { database[:branches].where(repository_id: 'reused-id').count > 0 }
      expect(repo_dir.join('refs')).to exist

      accept_confirm { click_on 'Delete project' }
      wait_until(10) { database[:repositories].where(id: 'reused-id').count == 0 }
      wait_until(10) { !repo_dir.exist? }

      # a directory left behind by other means is cleared on create
      repo_dir.mkpath
      repo_dir.join('stale').write('x')
      visit '/projects/new'
      fill_in 'id', with: 'reused-id'
      fill_in 'name', with: 'Reused again'
      fill_in 'git_url', with: "file://#{fixture}"
      click_on 'Create'
      expect(page).to have_current_path('/projects/reused-id', ignore_query: true)
      expect(repo_dir.join('stale')).not_to exist
    end

    scenario 'lists projects ordered by id' do
      # inserted out of order; without ORDER BY the list followed the heap order
      %w[zeta-project alpha-project mid-project].each do |id|
        database[:repositories].insert(id: id, name: id, git_url: "file:///nowhere/#{id}.git",
                                       branch_trigger_include_match: '^__none__$')
      end
      visit '/projects/'
      wait_until(10) { tr_project('zeta-project') }
      expect(all('tr.project td.id').map(&:text)).to eq %w[alpha-project mid-project zeta-project]
    end
  end
end