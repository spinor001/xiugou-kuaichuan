package io.github.spinor001.xiugou;

import java.io.*;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import org.json.JSONArray;

/** Exercise actual range requests plus v1.4.x interrupted-task migration on the JDK. */
public final class DownloadPolicyTest {
    private static final int MIB=1<<20;
    private static int checks;
    private static void check(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
        checks++;
    }
    private static void model()throws Exception{
        String url="https://example.org/file.bin?token=old";
        JSONArray old=new JSONArray().put(url).put("file.bin").put(false).put(false).put(true)
            .put(false).put(128).put(100L).put("已暂停").put(1234).put(10000);
        SavedTask item=new SavedTask("id",old.toString());
        check("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad".equals(
                SavedTask.fingerprint("abc")),"SHA-256 link fingerprint");
        check(SavedTask.fingerprint(url).matches("[a-f0-9]{64}")&&
                !SavedTask.fingerprint(url).equals(SavedTask.fingerprint(url+"2")),"full query matters");
        check("https://example.org/file.bin?id=42&key=a%2Bb&v=1&v=2".equals(
                Transfer.resource(url+"&id=42&SIG=A&key=a%2Bb&x-Amz-Signature=Y&v=1&v=2&X-Goog-Expires=3")),
                "preserve object keys, order, case and escaping");
        check(item.canReplace()&&item.used==0&&item.priority==-1&&item.tree.isEmpty()&&item.selected==null,
            "migration without selection");
        check(!item.acceptsNetwork(false,false)&&item.acceptsNetwork(true,false),"disconnected and mobile data");
        BitSet bits=new BitSet();bits.set(0);bits.set(12);
        old.put(Base64.getEncoder().encodeToString(bits.toByteArray()));
        check(bits.equals(new SavedTask("bt",old.toString()).selected),"migration with selection");
        item.replaceSource("https://example.org/file.bin?token=new");
        item.tree="content://docs/tree/a";item.customName="存档";item.limitBps=12345;item.used=MIB;
        item.budget=100L*MIB;item.wifiOnly=true;item.priority=10;item.sha256=String.join("",Collections.nCopies(64,"a"));
        SavedTask loaded=new SavedTask(item.id,item.encode());
        check(loaded.encode().equals(item.encode())&&loaded.replaced,"task policy round-trip");
        check(!loaded.acceptsNetwork(false,true)&&!loaded.acceptsNetwork(true,false)&&loaded.acceptsNetwork(true,true),
                "Wi-Fi-only after restart");
        String uri="content://docs/tree/a/document/movie";
        JSONArray tracks=new JSONArray().put(new JSONArray().put("a/video.mp4").put(uri));
        JSONArray allFiles=new JSONArray().put(new JSONArray().put("a/video.mp4").put(uri).put(9).put("video.mp4"))
                .put(new JSONArray().put("a/readme").put(uri+"2").put(1).put("readme"));
        JSONArray row=loaded.completed("BT","已完成","downloads",10,tracks,allFiles,"");
        check(row.length()==10&&row.getJSONArray(4).length()==1&&row.getJSONArray(5).length()==2&&
                row.getString(6).equals(loaded.tree)&&row.getLong(7)>0,"BT history and media subset");
        check(row.getString(9).equals(SavedTask.fingerprint(loaded.source))&&!row.toString().contains("token="),
                "completed history excludes signed source");
        JSONArray single=loaded.completed("video.mp4","已完成",uri,9,null,new JSONArray().put(allFiles.opt(0)),loaded.sha256);
        check(single.isNull(4)&&single.getString(8).equals(loaded.sha256),"direct history carries verified hash");
        JSONArray existingRows=new JSONArray();
        for(int n=0;n<310;n++)existingRows.put(new JSONArray().put("old-"+n));
        JSONArray newest=SavedTask.prependHistory(Arrays.asList(single,row),existingRows);
        check(newest.length()==300&&newest.optJSONArray(0)==row&&newest.optJSONArray(1)==single&&
                newest.getJSONArray(299).getString(0).equals("old-297"),"300 newest rows, including attachment batches");
        for(String bad:new String[]{"file:///private", "http://user:pass@example.org/a",
                "https://example.org/x.m3u8","https://example.org/bad.torrent","https://x.com/j/status/101",
                "https://example.org/a.mpd","javascript:alert(1)"}){
            check(!SavedTask.validDirect(bad),"invalid replacement: "+bad);
        }
        check("资料.pdf".equals(DownloadName.customize("doc.pdf","../资料",false)),"custom base");
        check("app.apk".equals(DownloadName.customize("real.apk","app.tmp",false)),"APK suffix");
        check("movie.mp4".equals(DownloadName.customize("index.mp4","movie.m3u8",true)),"movie suffix");
        Set<String> existing=new HashSet<>(Arrays.asList("a.mp4","a (1).mp4","a.b","资料"));
        check("A (2).mp4".equals(DownloadName.available("A.mp4",false,existing)),"SAF duplicate");
        check("a.b (1)".equals(DownloadName.available("a.b",true,existing)),"SAF directory");
        check("资料 (1)".equals(DownloadName.available("资料",false,existing)),"SAF extensionless");
        existing.add(DownloadName.folded("Café.jpg"));
        check("Cafe\u0301 (1).jpg".equals(DownloadName.available("Cafe\u0301.jpg",false,existing)),
                "SAF Unicode normalization");
    }
    private static void changedResource(File file)throws Exception{
        try(TransferTest.Source source=new TransferTest.Source(3)){
            Transfer first=new Transfer();
            first.budget=MIB+16384;
            try{
                first.download(source.url+"?id=1&sig=A",file,128);
                throw new AssertionError("expected budget pause");
            }catch(Transfer.BudgetExceeded expected){
                check(first.done.get()==first.budget,"budget ending inside a range");
            }
            Transfer next=new Transfer();next.allowReplacement=true;
            next.download(source.url+"?id=1&sig=B",file,128);
            source.verify(file);
            check(next.restoredBytes==first.budget,"partial block reuse");
            Transfer other=new Transfer();other.allowReplacement=true;
            other.download(source.url+"?id=2&sig=C",file,128);
            source.verify(file);
            check(other.restoredBytes==0,"matching ETags on different object IDs do not allow reuse");
        }
    }
    private static String digest(File file)throws Exception{
        byte[] bytes=MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file.toPath()));
        StringBuilder out=new StringBuilder();
        for(byte b:bytes)out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
    private static void quota(File file,boolean changed,boolean weak)throws Exception{
        try(TransferTest.Source source=new TransferTest.Source(4)){
            source.modified=weak;
            Transfer first=new Transfer();
            first.budget=MIB+(weak?12345:0);
            try{
                first.download(source.url+"?sig=old",file,8);
                throw new AssertionError("expected budget pause");
            }catch(Transfer.BudgetExceeded expected){
                check(first.done.get()==first.budget&&first.used.get()==first.budget,"aggregate budget");
                check(source.sent.get()==first.budget+1,"server sends only the budget and one probe byte");
            }
            if(changed)source.version++;
            Transfer next=new Transfer();
            next.used.set(first.used.get());next.allowReplacement=true;
            next.download(source.url+"?sig=new",file,4);
            source.verify(file);
            long reuse=changed||weak?0:MIB;
            check(next.restoredBytes==reuse,"cross-URL checkpoint identity");
            check(next.used.get()==4*MIB+first.budget-reuse,"cumulative accounting");
            String hash=digest(file);
            check(hash.equals(next.verify(file,hash.toUpperCase(Locale.ROOT))),"SHA-256");
            try{
                next.verify(file,hash.replaceFirst("^.",hash.startsWith("0")?"1":"0"));
                throw new AssertionError("digest mismatch");
            }catch(IOException e){check(e.getMessage().contains("SHA-256"),"reject bad data");}
            System.out.println("4 MiB, changed="+changed+", Last-Modified="+weak+
                ", paused="+first.done.get()+", reused="+next.restoredBytes+", used="+next.used.get());
        }
    }
    private static void speed(File file)throws Exception{
        try(TransferTest.Source source=new TransferTest.Source(2)){
            Transfer tx=new Transfer();
            tx.limitBps=1024*1024;
            long start=System.nanoTime();
            tx.download(source.url,file,128);
            double seconds=(System.nanoTime()-start)/1e9;
            source.verify(file);
            check(tx.used.get()==source.size&&seconds>=1.85,"task-wide throttling");
            System.out.printf(Locale.ROOT,"2 MiB / 1 MiB per second: %.3f s, peak %d requests%n",seconds,source.peak.get());
        }
    }
    public static void main(String[] args)throws Exception{
        model();
        Transfer bt=new Transfer();
        bt.budget=500;bt.accountBt(100);bt.accountBt(100);bt.accountBt(500);
        check(bt.used.get()==500,"BT cumulative samples");
        try{bt.accountBt(510);throw new AssertionError("BT should stop");}
        catch(Transfer.BudgetExceeded expected){check(bt.used.get()==510,"BT overshoot counted");}
        File dir=Files.createTempDirectory("task-policy").toFile();
        File file=new File(dir,"payload");
        try{
            quota(file,false,false);
            quota(file,true,false);
            quota(file,false,true);
            changedResource(file);
            speed(file);
        }finally{
            for(File f:dir.listFiles())Files.deleteIfExists(f.toPath());
            Files.deleteIfExists(dir.toPath());
        }
        System.out.println(checks+" download policy checks passed");
    }
}
