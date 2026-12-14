require 'spec_helper'
require 'timeout'
require 'securerandom'

# Commits signed with an SSH key (git -c gpg.format=ssh) are verified like
# GPG-signed ones: against global SSH signing keys and those of the user
# owning the author's or committer's email address, also retroactively.
feature 'SSH signature verification' do

  let(:project_id) { "ssh-sig-#{SecureRandom.hex(4)}" }

  before :each do
    @admin = FactoryBot.create(:admin)
    @user  = FactoryBot.create(:user)
    @other = FactoryBot.create(:user)
    set_session_cookie @admin
  end

  after :each do
    remove_ssh_signed_repo
  end

  def add_project_and_fetch
    database[:repositories].insert(id: project_id, name: 'SSH signature test', git_url: @git_url,
                                   branch_trigger_include_match: '^__none__$')
    reload_server_repository_state
    wait_until(30) { head_commit }
  end

  def head_commit
    database[:commits].join(:branches, current_commit_id: :id)
      .where(Sequel[:branches][:repository_id] => project_id)
      .select(Sequel[:commits][:id], Sequel[:commits][:signature], Sequel[:commits][:signature_type],
              Sequel[:commits][:signature_fingerprint], Sequel[:commits][:signed_message]).first
  end

  def insert_key(user: nil, name: 'Release key')
    database[:ssh_signing_keys].insert(
      user_id: user&.id, name: name, fingerprint: @ssh_fingerprint,
      key_type: @ssh_public_key.split[0], public_key: @ssh_public_key.split[0, 2].join(' '))
  end

  scenario 'a commit signed with a global SSH key is verified at import and shown as signed' do
    create_ssh_signed_repo(email: 'signer@cider-ci.example')
    insert_key
    commit = add_project_and_fetch
    expect(commit[:signature_type]).to eq 'ssh'
    expect(commit[:signature]).to start_with '-----BEGIN SSH SIGNATURE-----'
    expect(commit[:signed_message]).not_to include 'SSH SIGNATURE'
    expect(commit[:signature_fingerprint]).to eq @ssh_fingerprint

    visit "/projects/#{project_id}/commits/#{commit[:id]}"
    expect(page).to have_css '.signature.trusted', text: 'Signed with an SSH key by'
    expect(page).to have_css '.signature.trusted', text: 'Release key'
    expect(page).to have_css '.signature.trusted', text: @ssh_fingerprint
  end

  scenario 'an untrusted SSH signature shows its key; adding the global key verifies, removing revokes' do
    create_ssh_signed_repo(email: 'signer@cider-ci.example', key_type: 'ecdsa')
    commit = add_project_and_fetch
    expect(commit[:signature_type]).to eq 'ssh'
    expect(commit[:signature_fingerprint]).to be_nil

    visit "/projects/#{project_id}/commits/#{commit[:id]}"
    expect(page).to have_css '.signature.untrusted', text: 'Signed with an SSH key that is not trusted'
    expect(page).to have_css '.signature.untrusted', text: @ssh_fingerprint

    visit '/admin/ssh-signing-keys/'
    expect(page).to have_content 'No SSH signing keys configured'
    fill_in 'public_key', with: @ssh_public_key
    click_on 'Add key'
    expect(page).to have_css 'table.ssh-signing-keys', text: @ssh_fingerprint
    # the name defaults to the key's comment
    expect(page).to have_css 'table.ssh-signing-keys a.key-name', text: 'signer@cider-ci.example'
    expect(head_commit[:signature_fingerprint]).to eq @ssh_fingerprint

    click_on 'signer@cider-ci.example'
    expect(page).to have_css '.ssh-signing-key-detail', text: @ssh_fingerprint
    click_on 'Remove this key'
    expect(page).to have_content 'No SSH signing keys configured'
    expect(head_commit[:signature_fingerprint]).to be_nil
  end

  scenario 'a user key verifies the commits of that user\'s email addresses only' do
    create_ssh_signed_repo(email: @user.email_address, key_type: 'rsa')
    # the key as another user's: their addresses are not the commit's
    insert_key(user: @other, name: 'Not the author')
    commit = add_project_and_fetch
    expect(commit[:signature_fingerprint]).to be_nil
    database[:ssh_signing_keys].delete

    # the author adds it on their own account
    set_session_cookie @user
    visit "/users/#{@user.id}"
    click_on 'Manage SSH signing keys'
    fill_in 'Name', with: 'My laptop'
    fill_in 'public_key', with: @ssh_public_key
    click_on 'Add key'
    expect(page).to have_css 'table.ssh-signing-keys', text: 'My laptop'
    expect(head_commit[:signature_fingerprint]).to eq @ssh_fingerprint

    visit "/projects/#{project_id}/commits/#{commit[:id]}"
    expect(page).to have_css '.signature.trusted', text: 'Signed with an SSH key by'

    # the user's page lists the key, as it lists the GPG keys
    visit "/users/#{@user.id}"
    within('dd.ssh-signing-keys') do
      expect(page).to have_link 'My laptop'
      expect(page).to have_content @ssh_fingerprint
    end
  end

  scenario 'a signature for another namespace than git is not verified' do
    create_ssh_signed_repo(email: 'signer@cider-ci.example', sign: :namespace)
    insert_key
    commit = add_project_and_fetch
    expect(commit[:signature_type]).to eq 'ssh'
    expect(commit[:signature_fingerprint]).to be_nil
  end

  scenario 'a commit whose content differs from what was signed is not verified' do
    create_ssh_signed_repo(email: 'signer@cider-ci.example', sign: :tampered)
    insert_key
    commit = add_project_and_fetch
    expect(commit[:signature_type]).to eq 'ssh'
    expect(commit[:signature_fingerprint]).to be_nil
    visit "/projects/#{project_id}/commits/#{commit[:id]}"
    expect(page).to have_css '.signature.untrusted', text: @ssh_fingerprint
  end

  scenario 'not an SSH public key is refused' do
    create_ssh_signed_repo(email: 'signer@cider-ci.example')
    visit '/admin/ssh-signing-keys/'
    fill_in 'public_key', with: 'ssh-ed25519 not-a-key'
    click_on 'Add key'
    expect(page).to have_content 'Request ERROR 422'
    expect(database[:ssh_signing_keys].count).to eq 0
  end
end
