package md.routebridge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.UUID;

@Component
final class ProofStorage {
    private final Path root;

    ProofStorage(@Value("${routebridge.proof-dir}") String root) {
        this.root=Path.of(root).toAbsolutePath().normalize();
    }

    Path path(UUID tenant,UUID id) {
        return root.resolve(tenant.toString()).resolve(id.toString());
    }

    void erase(UUID tenant,UUID id) throws IOException {
        Path file=path(tenant,id);
        if (!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file.getParent()))
            throw new IOException("Proof volume unavailable");
        try {
            if (!Files.readAttributes(file,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS).isRegularFile())
                throw new IOException("Invalid proof file");
        } catch (NoSuchFileException missing) { return; }
        Files.deleteIfExists(file);
    }
}
