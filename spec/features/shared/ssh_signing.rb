require 'fileutils'
require 'open3'
require 'tmpdir'

# A passwordless SSH key and a bare git repository with one commit signed
# with it (git -c gpg.format=ssh). Sets @ssh_public_key (the .pub line),
# @ssh_fingerprint (SHA256:...), @ssh_key_file and @git_url; remove it with
# remove_ssh_signed_repo.
#
# sign: :git      a regular SSH-signed commit
#       :namespace a commit whose signature was made for another namespace
#                  than "git" (valid key, valid signature, wrong purpose)
#       :tampered  a commit whose message differs from what was signed
def create_ssh_signed_repo(email:, name: 'CI SSH Signer', key_type: 'ed25519', sign: :git, files: {})
  @ssh_dir  = Dir.mktmpdir('cis-', '/tmp')
  @ssh_key_file = File.join(@ssh_dir, 'key')
  key_args = key_type == 'rsa' ? %w[-t rsa -b 3072] : ['-t', key_type]
  system('ssh-keygen', '-q', *key_args, '-N', '', '-C', email, '-f', @ssh_key_file,
         out: File::NULL, err: File::NULL) or raise 'ssh-keygen failed'
  @ssh_public_key  = File.read("#{@ssh_key_file}.pub").strip
  @ssh_fingerprint = `ssh-keygen -lf #{@ssh_key_file}.pub`.split[1]

  @ssh_work_dir = Dir.mktmpdir('cis-w-', '/tmp')
  @ssh_bare_dir = Dir.mktmpdir('cis-b-', '/tmp')
  git = lambda do |*args, stdin: nil|
    out, err, status = Open3.capture3(
      { 'GIT_CONFIG_GLOBAL' => '/dev/null', 'GIT_CONFIG_SYSTEM' => '/dev/null' },
      'git', '-c', "user.email=#{email}", '-c', "user.name=#{name}", '-c', 'init.defaultBranch=master',
      *args, chdir: @ssh_work_dir, stdin_data: stdin)
    raise "git #{args.join(' ')}: #{err}" unless status.success?
    out.strip
  end
  git.call('init', '-q')
  File.write(File.join(@ssh_work_dir, 'README.md'), '# SSH signing test')
  files.each { |path, content| File.write(File.join(@ssh_work_dir, path), content) }
  git.call('add', '.')

  if sign == :git
    git.call('-c', 'gpg.format=ssh', '-c', "user.signingkey=#{@ssh_key_file}.pub",
             'commit', '-q', '-S', '-m', 'SSH signed test commit')
  else
    # the commit object by hand: sign the payload with ssh-keygen, then put
    # the signature into the gpgsig header as git does
    tree = git.call('write-tree')
    now  = Time.now.to_i
    payload = "tree #{tree}\nauthor #{name} <#{email}> #{now} +0000\n" \
              "committer #{name} <#{email}> #{now} +0000\n\nSSH signed test commit\n"
    payload_file = File.join(@ssh_dir, 'payload')
    File.write(payload_file, payload)
    namespace = sign == :namespace ? 'file' : 'git'
    system('ssh-keygen', '-Y', 'sign', '-f', @ssh_key_file, '-n', namespace, payload_file,
           out: File::NULL, err: File::NULL) or raise 'ssh-keygen -Y sign failed'
    sig = File.read("#{payload_file}.sig").strip.split("\n").join("\n ")
    payload = payload.sub('SSH signed test commit', 'Another message than the signed one') if sign == :tampered
    head, body = payload.split("\n\n", 2)
    commit = "#{head}\ngpgsig #{sig}\n\n#{body}"
    sha = git.call('hash-object', '-t', 'commit', '-w', '--stdin', stdin: commit)
    git.call('update-ref', 'refs/heads/master', sha)
  end
  @ssh_commit_id = git.call('rev-parse', 'refs/heads/master')
  system("git clone -q --bare #{@ssh_work_dir} #{@ssh_bare_dir}/repo.git", out: File::NULL, err: File::NULL)
  @git_url = "file://#{@ssh_bare_dir}/repo.git"
end

def remove_ssh_signed_repo
  [@ssh_dir, @ssh_work_dir, @ssh_bare_dir].compact.each { |dir| FileUtils.rm_rf(dir) }
end
