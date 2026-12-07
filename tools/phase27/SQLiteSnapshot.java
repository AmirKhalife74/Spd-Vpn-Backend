package spd.qa;

import com.google.gson.Gson;
import org.sqlite.SQLiteConnection;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.util.*;

/** Consistent SQLite native snapshot to a NEW destination; never overwrite a live database. */
public final class SQLiteSnapshot {
    public static void main(String[] args) throws Exception {
        if(args.length!=2)throw new IllegalArgumentException("SOURCE_AND_NEW_DESTINATION_REQUIRED");
        Path source=Path.of(args[0]).toAbsolutePath(),target=Path.of(args[1]).toAbsolutePath();
        if(!Files.isRegularFile(source)||Files.exists(target)||source.equals(target))throw new IllegalStateException("UNSAFE_SNAPSHOT_PATH");
        Class.forName("org.sqlite.JDBC");
        Files.createFile(target,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try(Connection connection=DriverManager.getConnection("jdbc:sqlite:"+source.toUri()+"?mode=ro")) {
            connection.createStatement().execute("PRAGMA query_only=ON");
            int code=connection.unwrap(SQLiteConnection.class).getDatabase().backup("main",target.toString(),null);
            if(code!=0)throw new IllegalStateException("SQLITE_SNAPSHOT_FAILED");
        }
        Map<String,Object> result=new LinkedHashMap<>();result.put("consistentSnapshotCreated",true);
        try(Connection connection=DriverManager.getConnection("jdbc:sqlite:"+target.toUri()+"?mode=ro")) {
            try(ResultSet rows=connection.createStatement().executeQuery("PRAGMA integrity_check")){result.put("integrityOk",rows.next()&&"ok".equals(rows.getString(1)));}
            try(ResultSet rows=connection.createStatement().executeQuery("PRAGMA user_version")){rows.next();result.put("userVersion",rows.getInt(1));}
            Map<String,Long> counts=new LinkedHashMap<>();
            for(String name:List.of("accounts","plans","user_sessions","registrations","installation_credentials","jobs")) {
                try(ResultSet present=connection.createStatement().executeQuery("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='"+name+"'")) {
                    if(present.next()&&present.getInt(1)>0)try(ResultSet rows=connection.createStatement().executeQuery("SELECT count(*) FROM "+name)){rows.next();counts.put(name,rows.getLong(1));}
                }
            }
            result.put("aggregateCounts",counts);
            try(ResultSet rows=connection.createStatement().executeQuery("SELECT max(version) FROM schema_migrations")){rows.next();result.put("operationsSchema",rows.getInt(1));}catch(SQLException absent){}
        }
        result.put("bytes",Files.size(target));System.out.println(new Gson().toJson(result));
    }
}
