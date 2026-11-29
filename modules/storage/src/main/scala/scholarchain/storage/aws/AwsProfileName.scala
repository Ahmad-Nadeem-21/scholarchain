package scholarchain.storage.aws

import software.amazon.awssdk.profiles.ProfileFileSystemSetting

/** The NAME of the AWS profile the SDK's default credential chain will use (`AWS_PROFILE`, as the
  * SDK itself reads it), for a dry run to print. Makes no call, builds no client, reads no
  * credential.
  */
object AwsProfileName:
  def current(): Option[String] =
    val v = ProfileFileSystemSetting.AWS_PROFILE.getStringValue
    if v.isPresent then Some(v.get) else None
