require "openssl"
require "open3"

p12_path = File.join(ENV.fetch("KIRA_SECRET_DIR"), "distribution.p12")
password_path = File.join(ENV.fetch("KIRA_SECRET_DIR"), "distribution-password")
certificate_path = ENV.fetch("KIRA_CERTIFICATE_PEM")
private_key_path = ENV.fetch("KIRA_PRIVATE_KEY_PEM")

password = File.binread(password_path)
abort("Certificate password cannot be empty") if password.empty?

cert_pem = nil
key_pem = nil

begin
  container = OpenSSL::PKCS12.new(File.binread(p12_path), password)
  cert_pem = container.certificate&.to_pem
  key_pem = container.key&.to_pem
rescue OpenSSL::PKCS12::PKCS12Error
  # OpenSSL 3 on Linux disables legacy PKCS#12 ciphers (RC2/3DES) used by Apple p12 exports
  # unless -legacy is passed; keep the password strictly file-based so it never enters argv.
  cert_out, _err, cert_status = Open3.capture3(
    "openssl", "pkcs12", "-legacy", "-in", p12_path, "-clcerts", "-nokeys",
    "-passin", "file:#{password_path}"
  )
  key_out, _err, key_status = Open3.capture3(
    "openssl", "pkcs12", "-legacy", "-in", p12_path, "-nocerts", "-nodes",
    "-passin", "file:#{password_path}"
  )
  abort("Distribution certificate could not be opened with the supplied password") unless cert_status.success? && key_status.success?
  cert_pem = cert_out
  key_pem = key_out
ensure
  password.clear
end

abort("Distribution certificate container is incomplete") if cert_pem.to_s.empty? || key_pem.to_s.empty?

File.binwrite(certificate_path, cert_pem)
File.chmod(0o600, certificate_path)
File.binwrite(private_key_path, key_pem)
File.chmod(0o600, private_key_path)

puts "Distribution certificate and private key extracted without displaying signing metadata"
