import com.android.apksig.ApkVerifier;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
public class VerifyApk {
    public static void main(String[] args) throws Exception {
        ApkVerifier.Result result = new ApkVerifier.Builder(new File(args[0])).build().verify();
        if (!result.isVerified()) System.exit(2);
        if (result.getSignerCertificates().size() != 1) System.exit(3);
        Files.write(Path.of(args[1]), result.getSignerCertificates().get(0).getEncoded());
    }
}
