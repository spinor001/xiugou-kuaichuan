package io.github.spinor001.xiugou;

import java.io.*;
import java.util.*;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.*;


final class Swarm {
    static final List<String> TRACKER_HOSTS=Collections.unmodifiableList(Arrays.asList(
        "tracker.nekomi.cn","t1.hloli.org","tracker.aburaya.live"));
    static final long METADATA_TIMEOUT=180;

    // Be conservative with explicit sources, private tracker URLs and unknown parameters.
    static boolean canAddTrackers(String url){
        if(!url.startsWith("magnet:?")||url.indexOf('#')>=0)return false;
        boolean hash=false;
        for(String arg:url.substring(8).split("&")){
            if(arg.startsWith("xt=urn:btih:")||arg.startsWith("xt=urn:btmh:"))hash=true;
            else if(!arg.startsWith("dn=")&&!arg.startsWith("xl="))return false;
        }
        return hash;
    }

    static String timeoutReason(boolean dhtSeen,boolean peersSeen,boolean connected){
        if(connected)return "180 秒内未收到完整元数据，请换用原始种子或稍后重试";
        if(peersSeen)return "180 秒内未连上已发现的节点，请检查网络或稍后重试";
        if(!dhtSeen)return "180 秒内未发现 DHT 节点，请检查 UDP 网络或使用带 Tracker 的链接";
        return "DHT 已连接，180 秒内未发现该资源的节点，请稍后重试或使用原始种子";
    }

    static List<File> download(Transfer job,File dir,String magnet,byte[] data,boolean extraTrackers)throws Exception{
        job.phase="BT 初始化";
        SettingsPack settings=new SettingsPack().connectionsLimit(80).listenInterfaces("0.0.0.0:0,[::]:0");
        settings.setEnableDht(true);
        settings.setMaxMetadataSize(8*1024*1024);
        if(data==null&&extraTrackers&&canAddTrackers(magnet)){
            settings.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(),true);
        }
        settings.setEnableLsd(false);
        settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(),false);
        settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(),false);
        settings.setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(),true);
        SessionManager session=new SessionManager();
        try{
            session.start(new SessionParams(settings));
            Sha1Hash hash;
            if(data==null){
                AddTorrentParams params=AddTorrentParams.parseMagnetUri(magnet);
                hash=params.getInfoHashes().getBest();
                if(extraTrackers&&canAddTrackers(magnet)&&params.getTrackers().isEmpty()&&params.peers().isEmpty()){
                    List<String> urls=new ArrayList<>();
                    for(String host:TRACKER_HOSTS)urls.add("https://"+host+"/announce");
                    params.setTrackers(urls);
                    params.setTrackerTiers(Arrays.asList(0,1,2));
                }
                params.setSavePath(dir.getAbsolutePath());
                if(params.getName().isEmpty())params.setName(hash.toHex());
                session.swig().async_add_torrent(params.swig());
            }else{
                // load_torrent_file retains announce tiers and web seeds outside the info dictionary.
                File source=File.createTempFile("source", ".torrent",dir);
                try{
                    try(FileOutputStream out=new FileOutputStream(source)){out.write(data);}
                    error_code ec=new error_code();
                    add_torrent_params params=libtorrent.load_torrent_file(source.getPath(),ec,new load_torrent_limits());
                    if(ec.value()!=0||params.ti_ptr()==null)throw new IOException("无效种子");
                    hash=new TorrentInfo(params.ti_ptr()).infoHashes().getBest();
                    params.setSave_path(dir.getAbsolutePath());
                    session.swig().async_add_torrent(params);
                }finally{source.delete();}
            }
            long began=System.nanoTime();
            boolean dhtSeen=false,peersSeen=false,connected=false;
            while(true){
                job.check();
                long elapsed=(System.nanoTime()-began)/1_000_000_000L;
                TorrentHandle h=session.find(hash);
                if(h==null||!h.isValid()){
                    if(elapsed>=20)throw new IOException("无法加载种子");
                }else{
                    TorrentStatus status=h.status(true);
                    if(status.errorCode().getValue()!=0)throw new IOException(status.errorCode().getMessage());
                    long nodes=session.dhtNodes();
                    int known=status.listPeers(),online=status.numPeers();
                    if(!status.hasMetadata()){
                        // Retry the initial lookup once when a cold DHT has bootstrapped.
                        if(!dhtSeen&&nodes>0&&known==0&&online==0)h.forceDHTAnnounce();
                        dhtSeen|=nodes>0;
                        peersSeen|=known>0;
                        connected|=online>0;
                        if(elapsed>=METADATA_TIMEOUT)throw new IOException(timeoutReason(dhtSeen,peersSeen,connected));
                    }
                    job.phase=(status.hasMetadata()?"BT 下载":"获取元数据")+" · "+elapsed+" 秒"+
                        "\nDHT "+nodes+" · 已知节点 "+known+" · 已连接 "+online;
                    job.done.set(status.totalWantedDone());job.total=status.totalWanted();
                    if(status.hasMetadata()&&status.isSeeding()){
                        h.pause();
                        List<File> files=new ArrayList<>();
                        TorrentInfo info=h.torrentFile();
                        FileStorage storage=info.files();
                        for(int i=0;i<storage.numFiles();i++){
                            if(storage.padFileAt(i))continue;
                            File f=new File(dir,storage.filePath(i));
                            if(!f.getCanonicalPath().startsWith(dir.getCanonicalPath()+File.separator)
                                    ||!f.isFile()||f.length()!=storage.fileSize(i))throw new IOException("BT 文件校验异常");
                            files.add(f);
                        }
                        if(files.isEmpty())throw new IOException("种子没有有效文件");
                        return files;
                    }
                }
                Thread.sleep(500);
            }
        }finally{session.stop();}
    }
}
