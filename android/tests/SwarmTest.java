package io.github.spinor001.xiugou;

public final class SwarmTest {
    private static int checks;
    private static void check(boolean result){
        if(!result)throw new AssertionError("magnet check "+(checks+1));
        checks++;
    }
    public static void main(String[] args){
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
        System.out.println(checks+" magnet checks passed");
    }
}
