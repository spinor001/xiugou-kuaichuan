package io.github.spinor001.xiugou;

import java.io.IOException;
import java.util.*;

public final class SwarmTest {
    private static int checks;
    private static void check(boolean result){
        if(!result)throw new AssertionError("magnet check "+(checks+1));
        checks++;
    }
    private interface Checked {void run()throws IOException;}
    private static void rejects(Checked action){
        try{action.run();check(false);}catch(IOException expected){check(true);}
    }
    public static void main(String[] args)throws Exception{
        String uri="magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567";
        check(Swarm.canAddTrackers(uri));
        check(Swarm.canAddTrackers(uri+"&dn=example&xl=256"));
        for(String part:new String[]{"&tr=https%3A%2F%2Fexample.org","&x.pe=localhost","&tr.1=private",
                "&ws=https://example.org","&xs=https://example.org","#fragment","&unknown=1"}){
            check(!Swarm.canAddTrackers(uri+part));
        }
        check(!Swarm.canAddTrackers("https://example.org/file.torrent"));
        check(!Swarm.canAddTrackers("magnet:?dn=example"));
        check(Swarm.timeoutReason(false,false,false).contains("UDP"));
        check(Swarm.timeoutReason(true,false,false).contains("DHT 已连接"));
        check(Swarm.timeoutReason(false,true,false).contains("未连上"));
        check(Swarm.timeoutReason(false,true,true).contains("完整元数据"));
        long large=5L*1024*1024*1024;
        List<Swarm.Choice> files=Arrays.asList(new Swarm.Choice(0,"large.mp4",large),
                new Swarm.Choice(2,"small.txt",23)); // index 1 may be a pad file
        BitSet selected=new BitSet();
        check(Swarm.required(files,null)==large+23);
        rejects(()->Swarm.required(files,selected));
        selected.set(2);
        check(Swarm.required(files,selected)==23);
        selected.set(0);
        check(Swarm.required(files,selected)==large+23);
        rejects(()->Swarm.required(Arrays.asList(files.get(0),new Swarm.Choice(1,"b",Long.MAX_VALUE)),null));
        rejects(()->Swarm.checkSpace(large*2-1,large,0));
        rejects(()->Swarm.checkSpace(large-1,large,large));
        rejects(()->Swarm.checkSpace(Long.MAX_VALUE,Long.MAX_VALUE,0));
        Swarm.checkSpace(large*2,large,0);
        Swarm.checkSpace(large+512,large,large-512);
        Swarm.checkSpace(large,large,large);
        Swarm.checkSpace(large-1,large,1,true);
        rejects(()->Swarm.checkSpace(large-2,large,1,true));
        check(Swarm.rateLimit(0)==0&&Swarm.rateLimit(-1)==0);
        check(Swarm.rateLimit(500000)==500000&&Swarm.rateLimit(large)==Integer.MAX_VALUE);
        System.out.println(checks+" magnet and BT checks passed");
    }
}
