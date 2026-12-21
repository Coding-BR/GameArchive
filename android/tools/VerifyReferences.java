import org.gamearchive.mobile.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Run the Android rules against public trees. Never builds or executes downloaded code. */
class VerifyReferences {
    static String api(String endpoint, String query) {
        try {
            Process p = new ProcessBuilder("gh","api",endpoint,"--jq",query)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (p.waitFor() != 0) throw new IOException(endpoint);
            return out.strip();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    static String blob(String root, Entry e) {
        if (!e.getSha().matches("[a-f0-9]{40,64}")) throw new IllegalArgumentException();
        String data = api(root+"/git/blobs/"+e.getSha(),".content");
        return new String(Base64.getMimeDecoder().decode(data),StandardCharsets.UTF_8);
    }
    public static void main(String[] args) throws IOException {
        List<String> records = new ArrayList<>();
        for (Route route: Route.values()) for (String name: route.getReferences()) {
            String root = "repos/"+name;
            String description = api(root,"select(.private==false) | .description // empty");
            String[] lines = api(root+"/git/trees/HEAD?recursive=1",
                "select(.truncated==false) | .sha, (.tree[] | select(.size != null and (.mode|tonumber) != 120000) | [.path,.size,.sha] | @tsv)").split("\\R");
            List<Entry> files = new ArrayList<>();
            for (int i=1; i<lines.length; i++) {
                String[] f=lines[i].split("\\t");
                files.add(new Entry(f[0],Long.parseLong(f[1]),f[2]));
            }
            String url="https://github.com/"+name;
            Repo r=new Repo(RepoUrl.INSTANCE.id(url),url,name,description,"",Platform.UNKNOWN,
                Kind.REVIEW,"","GitHub","catalog","","",false,"");
            String text=blob(root,files.stream().filter(f->f.getPath().equalsIgnoreCase("README.md")).findFirst().orElseThrow());
            Repo tagged=Objects.requireNonNull(Signals.INSTANCE.infer(r,text,files,Platform.X360),name);
            Check result=SourceCheck.INSTANCE.inspect(files,false,true,description,e->blob(root,e));
            if (result.getGrade()!=Grade.SOURCE && result.getGrade()!=Grade.PARTIAL)
                throw new IllegalStateException(name+" "+result.getDetail());
            String[] fields = {url,lines[0],tagged.getRoute(),tagged.getPlatform().name(),tagged.getKind().name(),
                result.getGrade().name(),tagged.getEvidence(),result.getDetail()};
            for (String field:fields) if (field.matches("(?s).*[\\t\\r\\n].*")) throw new IllegalStateException();
            records.add(String.join("\t",fields));
            System.out.println(name+" "+tagged.getRoute()+" "+result.getGrade());
        }
        java.nio.file.Files.write(java.nio.file.Path.of("app/src/main/assets/references.tsv"), records, StandardCharsets.UTF_8);
    }
}
