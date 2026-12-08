package md.routebridge;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;

@Component
final class ProofStorage {
    static final int MAX_BYTES=5*1024*1024;
    private final Path root;
    private final boolean posix;

    private static final class InvalidProofFile extends IOException {
        InvalidProofFile() { super("Invalid stored proof"); }
    }

    ProofStorage(@Value("${routebridge.proof-dir}") String root) {
        this.root=Path.of(root).toAbsolutePath().normalize();
        this.posix=this.root.getFileSystem().supportedFileAttributeViews().contains("posix");
    }

    Path path(UUID tenant,UUID id) {
        return directory(tenant).resolve(id.toString());
    }

    Path directory(UUID tenant) { return root.resolve(tenant.toString()); }

    void requireRoot() throws IOException {
        if (!Files.isDirectory(root,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Proof volume unavailable");
    }

    boolean store(UUID tenant,UUID id,byte[] bytes,boolean repair) throws IOException {
        Files.createDirectories(root);
        requireRoot();
        Path file=path(tenant,id);
        privateDirectory(file.getParent());
        if (repair) {
            var existing=attributes(file);
            if (existing!=null && !existing.isRegularFile()) throw new IOException("Invalid proof file");
            if (existing!=null && existing.size()==bytes.length && Arrays.equals(bytes,Files.readAllBytes(file))) {
                if (posix) synchronize(file);
                synchronizePublication(file.getParent());
                return false;
            }
        }
        Path stage=Files.createTempFile(file.getParent(),"upload-"+id+"-",".tmp");
        try {
            try (var channel=FileChannel.open(stage,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
                var input=ByteBuffer.wrap(bytes);
                while (input.hasRemaining()) channel.write(input);
                channel.force(true);
            }
            Files.move(stage,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            synchronizePublication(file.getParent());
        } finally { Files.deleteIfExists(stage); }
        return true;
    }

    private void synchronizePublication(Path directory) throws IOException {
        synchronizeDirectory(directory);
        synchronizeDirectory(root);
    }

    private void synchronizeDirectory(Path directory) throws IOException {
        if (posix) synchronize(directory);
    }

    void synchronize(Path path) throws IOException {
        try (var channel=FileChannel.open(path,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            channel.force(true);
        }
    }

    byte[] readVerified(UUID tenant,UUID id,int size,String hash) throws IOException {
        try (var source=openExpectedFile(tenant,id,size)) {
            byte[] bytes=source.readNBytes(size+1);
            if (bytes.length!=size || !hash.equals(Db.sha(bytes))) throw new InvalidProofFile();
            return bytes;
        }
    }

    boolean matches(UUID tenant,UUID id,int size,String hash) throws IOException {
        var digest=Db.sha256Digest();
        try (var source=new DigestInputStream(openExpectedFile(tenant,id,size),digest)) {
            byte[] buffer=new byte[8192];
            int remaining=size;
            while (remaining>0) {
                int chunk=Math.min(remaining,buffer.length);
                if (source.readNBytes(buffer,0,chunk)!=chunk) return false;
                remaining-=chunk;
            }
            return source.read()==-1 && hash.equals(HexFormat.of().formatHex(digest.digest()));
        } catch (InvalidProofFile|NoSuchFileException absent) { return false; }
    }

    private InputStream openExpectedFile(UUID tenant,UUID id,int size) throws IOException {
        if (size<0 || size>MAX_BYTES) throw new InvalidProofFile();
        requireRoot();
        var file=path(tenant,id);
        if (!Files.isDirectory(file.getParent(),LinkOption.NOFOLLOW_LINKS)) throw new InvalidProofFile();
        var info=attributes(file);
        if (info==null || !info.isRegularFile() || info.size()!=size) throw new InvalidProofFile();
        return Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS);
    }

    void quarantine(UUID tenant,UUID id) throws IOException {
        requireRoot();
        Path file=path(tenant,id);
        if (!directoryExists(file.getParent())) throw new IOException("Proof directory unavailable");
        var source=attributes(file);
        if (source==null || !source.isRegularFile()) throw new IOException("Invalid proof file");
        var container=root.resolve(".quarantine");
        privateDirectory(container);
        privateDirectory(container.resolve(tenant.toString()));
        var directory=quarantineDirectory(tenant,id);
        privateDirectory(directory);
        Files.move(file,directory.resolve(UUID.randomUUID().toString()),StandardCopyOption.ATOMIC_MOVE);
    }

    void erase(UUID tenant,UUID id) throws IOException {
        requireRoot();
        var directory=directory(tenant);
        if (directoryExists(directory)) {
            try (var stages=Files.newDirectoryStream(directory,"upload-"+id+"-*.tmp")) {
                for (var stage:stages) eraseFile(stage);
            }
            eraseFile(path(tenant,id));
            // A failed previous sync can leave the names already absent in the filesystem cache.
            synchronizeDirectory(directory);
        }

        var quarantineRoot=root.resolve(".quarantine");
        var quarantine=quarantineDirectory(tenant,id);
        if (directoryExists(quarantineRoot)) {
            var quarantineTenant=quarantine.getParent();
            if (directoryExists(quarantineTenant)) {
                if (directoryExists(quarantine)) {
                    try (var copies=Files.newDirectoryStream(quarantine)) {
                        for (var copy:copies) eraseFile(copy);
                    }
                    synchronizeDirectory(quarantine);
                    Files.deleteIfExists(quarantine);
                }
                synchronizeDirectory(quarantineTenant);
            }
            synchronizeDirectory(quarantineRoot);
        }
        synchronizeDirectory(root);
    }

    private Path quarantineDirectory(UUID tenant,UUID id) {
        return root.resolve(".quarantine").resolve(tenant.toString()).resolve(id.toString());
    }

    private void privateDirectory(Path directory) throws IOException {
        try {
            if (posix)
                Files.createDirectory(directory,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            else Files.createDirectory(directory);
        } catch (FileAlreadyExistsException existing) {
            if (!Files.isDirectory(directory,LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid proof directory");
        }
    }

    static BasicFileAttributes attributes(Path file) throws IOException {
        try { return Files.readAttributes(file,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException missing) { return null; }
    }

    private boolean directoryExists(Path directory) throws IOException {
        var info=attributes(directory);
        if (info!=null && !info.isDirectory()) throw new IOException("Invalid proof directory");
        return info!=null;
    }

    static void eraseFile(Path file) throws IOException {
        var info=attributes(file);
        if (info==null) return;
        if (!info.isRegularFile()) throw new IOException("Invalid proof file");
        Files.deleteIfExists(file);
    }
}
