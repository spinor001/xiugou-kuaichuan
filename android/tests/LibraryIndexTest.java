package io.github.spinor001.xiugou;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;

public final class LibraryIndexTest {
    private static int checks;
    private static void check(boolean value,String message){
        if(!value)throw new AssertionError(message);
        checks++;
    }
    private interface Operation{void run()throws IOException;}
    private static void rejects(Operation bad){
        try{bad.run();throw new AssertionError("expected failure");}
        catch(IOException expected){checks++;}
    }
    private static final class File implements LibraryIndex.Source {
        final String id;
        final byte[] data;
        int reads;
        File(String id,String content){this.id=id;data=content.getBytes(StandardCharsets.UTF_8);}
        public String key(){return id;}
        public long bytes(){return data.length;}
        public String digest(LibraryIndex.Progress tick)throws IOException{
            reads++;
            return LibraryIndex.digest(new ByteArrayInputStream(data),data.length,tick);
        }
    }
    private static JSONArray row(Object... args){
        JSONArray data=new JSONArray();for(Object x:args)data.put(x);return data;
    }
    public static void main(String[] args)throws Exception{
        final String one="content://local/1",two="content://local/2",three="content://local/3";
        JSONArray tracks=row(row("show/a.MP4",one),row("show/b.m4a",two));
        JSONArray files=row(row("show/a.MP4",one,300,"a.MP4"),row("show/b.m4a",two,500,"b.m4a"),
                row("notes.txt",three,10,"notes.txt"));
        JSONArray group=row("BT · 3 个文件","已完成","downloads",810,tracks,files,"content://tree",20,"","fingerprint");
        JSONArray legacy=row("example.apk","已完成","content://local/4",150);
        JSONArray oldBT=row("BT · 2 个文件","已完成","downloads",1234,row(row("video.mkv","content://local/5")));
        JSONArray oldUnknown=row("BT · 3 个文件","已完成","downloads",1200);
        JSONArray history=row(group,legacy,oldBT,oldUnknown,row("broken","","",10));
        List<LibraryIndex.Item> list=LibraryIndex.read(history);
        check(list.size()==6,"all compatible entries");
        check(list.get(1).track==1&&list.get(2).track==-1,"playlist indexes");
        check(list.get(2).tree.equals("content://tree"),"tree URI");
        check(list.get(4).bytes==-1&&list.get(4).track==0,"v1.4 playlist");
        check(list.get(5).legacy!=null,"unindexed old task");
        check(LibraryIndex.filter(list,"SHOW",1,0,null,null).size()==1,"category + search");
        check(LibraryIndex.filter(list,"",0,0,two,null).get(0).name.equals("b.m4a"),"focus URI");
        check(LibraryIndex.filter(list,"",0,4,null,null).get(0).bytes==10,"ascending sort");
        check(LibraryIndex.filter(list,"",0,3,null,null).get(5).bytes==-1,"unknown size");
        check(LibraryIndex.filter(list,"",0,0,null,Collections.singletonMap(one,1)).size()==1,"duplicate filter");
        check(LibraryIndex.category("app.APK")==4&&LibraryIndex.category("sample.zip")==5,"file categories");
        JSONArray kept=LibraryIndex.without(history,one,null);
        JSONArray first=kept.getJSONArray(0);
        check(first.getLong(3)==510&&first.getJSONArray(5).length()==2,"group aggregate");
        check(first.getJSONArray(4).length()==1&&first.getString(9).equals("fingerprint"),"playlist and unrelated slots");
        kept=LibraryIndex.without(kept,two,null);
        check(kept.getJSONArray(0).isNull(4)&&kept.getJSONArray(0).getJSONArray(5).length()==1,"non-media remains");
        kept=LibraryIndex.without(kept,three,null);
        check(kept.length()==4,"empty group pruned");
        kept=LibraryIndex.without(kept,"downloads",oldUnknown.toString());
        check(kept.length()==3&&kept.getJSONArray(1).getJSONArray(4).length()==1,"legacy siblings preserved");
        check(LibraryIndex.rename("a.mp4","第一集.MP4").equals("第一集.MP4"),"safe rename");
        rejects(()->LibraryIndex.rename("a.mp4","a.apk"));
        rejects(()->LibraryIndex.rename("a.txt","../b.txt"));
        rejects(()->LibraryIndex.rename("a.txt","b\u202E.txt"));
        rejects(()->LibraryIndex.digest(new ByteArrayInputStream(new byte[1]),2,n->{}));
        File a=new File("one","abc"),b=new File("two","abc"),c=new File("three","def"),d=new File("four","xyz!");
        check(a.digest(n->{}).equals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"),"SHA-256");
        a.reads=0;
        List<File> candidates=Arrays.asList(a,a,b,c,d);
        LibraryIndex.Matches matches=LibraryIndex.duplicates(candidates,(i,total,n)->check(total==3,"hash shortlist"));
        check(matches.count==1&&matches.groups.size()==2&&matches.groups.get("one").equals(matches.groups.get("two")),
                "same size plus matching hash");
        check(a.reads==1&&b.reads==1&&c.reads==1&&d.reads==0,"unique files and URI aliases skipped");
        rejects(()->LibraryIndex.duplicates(candidates,(i,total,n)->{throw new InterruptedIOException();}));
        System.out.println(checks+" library checks passed");
    }
}
