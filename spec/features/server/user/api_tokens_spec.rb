require 'spec_helper'
require 'net/http'
require 'json'
require 'digest'

# API tokens for scripts and agents: created on the user's account page (the
# secret is shown once), sent as `Authorization: token …`, scoped read /
# write / admin read / admin write.
feature 'User API tokens' do

  before :each do
    @admin = FactoryBot.create(:admin)
    @user  = FactoryBot.create(:user)
  end

  def request(method, path, token: nil, body: nil, session: nil)
    uri = URI("#{http_base_url}#{path}")
    req = Net::HTTP.const_get(method.to_s.capitalize).new(uri)
    req['Accept'] = 'application/json'
    req['Authorization'] = "token #{token}" if token
    req['Cookie'] = "cider-ci-session=#{session.session_token}" if session
    if body
      req['Content-Type'] = 'application/json'
      req.body = body.to_json
    end
    Net::HTTP.start(uri.host, uri.port) { |http| http.request(req) }
  end

  def insert_token(user, **attrs)
    secret = SecureRandom.hex(16)
    database[:api_tokens].insert({ user_id: user.id, token_hash: Digest::SHA256.hexdigest(secret),
                                   token_part: secret[0, 5] }.merge(attrs))
    secret
  end

  scenario 'creating a token on the account page, the secret is shown once and works' do
    set_session_cookie @user
    visit "/users/#{@user.id}"
    click_on 'Manage API tokens'
    expect(page).to have_content 'No API tokens'
    expect(page).not_to have_field('admin read') # not an admin

    fill_in 'Description', with: 'my agent'
    click_on 'Create token'
    expect(page).to have_css '.new-token'
    secret = find('#new-token-secret').text
    expect(secret.length).to be >= 32
    expect(page).to have_css 'table.api-tokens tr', text: 'my agent'
    expect(page).to have_css 'table.api-tokens .badge', text: 'read'
    expect(page).not_to have_css 'table.api-tokens .badge', text: 'write'

    row = database[:api_tokens].where(user_id: @user.id).first
    expect(row[:token_hash]).to eq Digest::SHA256.hexdigest(secret)
    expect(row[:token_part]).to eq secret[0, 5]
    expect(row[:expires_at]).to be > Time.now + 360 * 24 * 3600

    res = request(:get, '/jobs/', token: secret)
    expect(res.code).to eq '200'
    expect(JSON.parse(res.body)).to be_a Hash
    expect(database[:api_tokens].where(id: row[:id]).get(:last_used_at)).to be

    # the page after reload: no secret any more, revoke, then delete
    visit "/users/#{@user.id}/api-tokens/"
    expect(page).not_to have_css '.new-token'
    click_on 'Revoke'
    expect(page).to have_css 'table.api-tokens .badge', text: 'revoked'
    expect(request(:get, '/jobs/', token: secret).code).to eq '401'
    accept_confirm { click_on 'Delete' }
    expect(page).to have_content 'No API tokens'
  end

  scenario 'read-only token: GET ok, writes and admin routes forbidden' do
    secret = insert_token @user
    expect(request(:get, '/jobs/', token: secret).code).to eq '200'
    expect(request(:get, "/users/#{@user.id}", token: secret).code).to eq '200'
    expect(request(:post, "/users/#{@user.id}/gpg-keys/", token: secret,
                   body: { name: 'k', ascii_key: STATIC_GPG_KEY }).code).to eq '403'
    expect(request(:get, '/admin/settings', token: secret).code).to eq '403'
    expect(request(:get, "/users/#{@admin.id}", token: secret).code).to eq '403'
  end

  scenario 'write token: the user\'s writes work, but tokens are not managed with a token' do
    secret = insert_token @user, scope_write: true
    expect(request(:post, "/users/#{@user.id}/gpg-keys/", token: secret,
                   body: { name: 'k', ascii_key: STATIC_GPG_KEY }).code).to eq '200'
    expect(database[:gpg_keys].where(user_id: @user.id).count).to eq 1
    expect(request(:post, "/users/#{@user.id}/api-tokens/", token: secret,
                   body: { description: 'sneaky' }).code).to eq '403'
    expect(database[:api_tokens].where(user_id: @user.id).count).to eq 1
    expect(request(:get, "/users/#{@user.id}/api-tokens/", token: secret).code).to eq '200'
  end

  scenario 'admin scopes: admin read opens the admin routes for GET only' do
    read_only = insert_token @admin
    expect(request(:get, '/admin/settings', token: read_only).code).to eq '403'

    admin_read = insert_token @admin, scope_write: true, scope_admin_read: true
    expect(request(:get, '/admin/settings', token: admin_read).code).to eq '200'
    expect(request(:get, "/users/#{@user.id}", token: admin_read).code).to eq '200'
    expect(request(:patch, "/users/#{@user.id}", token: admin_read, body: { login: @user.login, name: 'x' }).code).to eq '403'

    admin_write = insert_token @admin, scope_write: true, scope_admin_read: true, scope_admin_write: true
    expect(request(:patch, "/users/#{@user.id}", token: admin_write, body: { login: @user.login, name: 'renamed' }).code).to eq '200'
    expect(database[:users].where(id: @user.id).get(:name)).to eq 'renamed'
  end

  scenario 'unknown, revoked and expired tokens are rejected with 401; executor routes ignore them' do
    expect(request(:get, '/jobs/', token: 'nope').code).to eq '401'
    revoked = insert_token @user, revoked: true
    expect(request(:get, '/jobs/', token: revoked).code).to eq '401'
    expired = insert_token @user, expires_at: Time.now - 60
    expect(request(:get, '/jobs/', token: expired).code).to eq '401'
    good = insert_token @user
    expect(request(:get, '/jobs/', token: good).code).to eq '200'
    expect(request(:get, '/jobs/').code).to eq '403' # no token, no session: not authorized at all
    expect(request(:get, '/executor/sync', token: good).code).not_to eq '200'
    # the git proxy the executors clone from checks its own bearer token
    res = request(:get, '/projects/some-project/git/info/refs?service=git-upload-pack', token: 'nope')
    expect(res.body).to match(/executor token/)
  end

  scenario 'a non-admin cannot create a token with admin scopes; an admin can' do
    res = request(:post, "/users/#{@user.id}/api-tokens/", session: @user, body: { scope_admin_read: true })
    expect(res.code).to eq '422'
    expect(database[:api_tokens].where(user_id: @user.id).count).to eq 0

    set_session_cookie @admin
    visit "/users/#{@admin.id}/api-tokens/"
    check 'admin write'
    fill_in 'Description', with: 'full'
    click_on 'Create token'
    expect(page).to have_css '.new-token'
    row = database[:api_tokens].where(user_id: @admin.id).first
    expect(row.values_at(:scope_read, :scope_write, :scope_admin_read, :scope_admin_write)).to eq [true] * 4
  end

  scenario 'the project\'s push webhook token is returned to admins only' do
    database[:repositories].insert(id: 'webhook-token-test', name: 'Webhook token test', git_url: 'local-webhook-token-test',
                                   branch_trigger_include_match: '^__none__$')
    webhook_token = database[:repositories].where(id: 'webhook-token-test').get(:update_notification_token).to_s

    res = request(:get, '/projects/webhook-token-test', token: insert_token(@user))
    expect(res.code).to eq '200'
    expect(JSON.parse(res.body)).not_to have_key 'update_notification_token'
    expect(res.body).not_to include webhook_token

    # an admin's token without the admin read scope is no admin either
    res = request(:get, '/projects/webhook-token-test', token: insert_token(@admin))
    expect(res.body).not_to include webhook_token

    res = request(:get, '/projects/webhook-token-test', token: insert_token(@admin, scope_admin_read: true))
    expect(JSON.parse(res.body)['update_notification_token']).to eq webhook_token
  end
end
