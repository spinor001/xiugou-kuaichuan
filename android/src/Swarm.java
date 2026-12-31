package io.github.spinor001.xiugou;

import java.io.*;
import java.util.*;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.*;


final class Swarm {
    static final List<String> TRACKER_HOSTS=Collections.unmodifiableList(Arrays.asList(
        "tracker.nekomi.cn","t1.hloli.org","tracker.aburaya.live"));
    static final long METADATA_TIMEOUT=180;

    static int rateLimit(long bytes){
        return bytes<=0?0:(int)Math.min(Integer.MAX_VALUE,bytes);
    }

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

    static final class SelectionRequired extends IOException {
        SelectionRequired(){super("请选择要下载的文件");}
    }

    static final class Choice {
        final int index;
        final String path;
        final long size;
        Choice(int index,String path,long size){this.index=index;this.path=path;this.size=size;}
    }

    static List<Choice> choices(File metadata)throws IOException{
        return choices(new TorrentInfo(metadata));
    }

    static List<Choice> choices(TorrentInfo info)throws IOException{
        FileStorage files=info.files();
        List<Choice> out=new ArrayList<>();
        for(int n=0;n<files.numFiles();n++){
            if(files.padFileAt(n))continue;
            if(files.fileAbsolutePath(n)||files.fileFlags(n).and_(FileStorage.FLAG_SYMLINK).non_zero())
                throw new IOException("无法安全保存种子中的链接或绝对路径");
            String path=files.filePath(n);
            if(path.startsWith("/")||Arrays.asList(path.split("/")).contains(".."))
                throw new IOException("种子文件路径无效");
            out.add(new Choice(n,path,files.fileSize(n)));
        }
        if(out.isEmpty())throw new IOException("种子没有有效文件");
        return out;
    }

    static long required(List<Choice> choices,BitSet selected)throws IOException{
        long bytes=0;
        int count=0;
        for(Choice c:choices){
            if(selected!=null&&!selected.get(c.index))continue;
            if(c.size<0||c.size>Long.MAX_VALUE-bytes)throw new IOException("种子文件总大小超出支持范围");
            bytes+=c.size;count++;
        }
        if(count==0)throw new IOException("至少选择一个文件");
        return bytes;
    }

    // One copy stays in app-private storage until every public file has been saved.
    static void checkSpace(long free,long wanted,long reusable)throws IOException{
        checkSpace(free,wanted,reusable,false);
    }
    static void checkSpace(long free,long wanted,long reusable,boolean externalTree)throws IOException{
        long publish=externalTree?0:wanted;
        if(publish>free||wanted-Math.min(wanted,reusable)>free-publish)
            throw new IOException(externalTree?"临时存储空间不足":"空间不足，下载和保存需预留临时文件及成品空间");
    }

    private static List<Choice> plan(TorrentInfo info,File dir,boolean choose,BitSet selected,boolean externalTree)throws IOException{
        List<Choice> files=choices(info);
        if(choose&&selected==null&&files.size()>1)throw new SelectionRequired();
        long wanted=required(files,selected);
        long existing=0;
        String root=dir.getCanonicalPath()+File.separator;
        for(Iterator<Choice> it=files.iterator();it.hasNext();){
            Choice c=it.next();
            if(selected!=null&&!selected.get(c.index)){it.remove();continue;}
            File f=new File(dir,c.path);
            if(!f.getCanonicalPath().startsWith(root))throw new IOException("种子文件路径无效");
            existing+=Math.min(c.size,f.length());
        }
        checkSpace(dir.getUsableSpace(),wanted,existing,externalTree);
        return files;
    }

    private static Priority[] priorities(TorrentInfo info,List<Choice> files){
        Priority[] values=Priority.array(Priority.IGNORE,info.numFiles());
        for(Choice c:files)values[c.index]=Priority.DEFAULT;
        return values;
    }

    // Store exactly the bencoded info dictionary. Re-encoding it may change the info hash.
    // On resume, tracker permissions and explicit peers still come from the original magnet.
    private static void cacheInfo(TorrentInfo info,File target)throws IOException{
        byte_span span=info.swig().get_info_section();
        long length=span.size();
        if(length<1||length>8*1024*1024)throw new IOException("磁链元数据大小无效");
        File tmp=new File(target.getParentFile(),"magnet.tmp");
        try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))){
            out.writeBytes("d4:info");
            for(int k=0;k<length;k++)out.writeByte(span.at(k));
            out.writeByte('e');
        }
        if(!tmp.renameTo(target))throw new IOException("无法缓存磁链元数据");
    }

    static List<File> download(Transfer job,File dir,String source,File metadata,boolean extraTrackers,
                               boolean choose,BitSet selected)throws Exception{
        return download(job,dir,source,metadata,extraTrackers,choose,selected,null);
    }

    static List<File> download(Transfer job,File dir,String source,File metadata,boolean extraTrackers,
                               boolean choose,BitSet selected,String taskId)throws Exception{
        job.phase="BT 初始化";
        boolean magnet=source.startsWith("magnet:");
        AddTorrentParams params;
        TorrentInfo info=null;
        Sha1Hash hash;
        if(magnet){
            params=AddTorrentParams.parseMagnetUri(source);
            hash=params.getInfoHashes().getBest();
            if(metadata.isFile()){
                info=new TorrentInfo(metadata);
                InfoHash hashes=info.infoHashes();
                if(!hash.equals(hashes.getBest())&&!(hashes.hasV1()&&hash.equals(hashes.getV1())))
                    throw new IOException("磁链缓存校验失败，请删除任务并重新添加");
                params.setTorrentInfo(info);
            }else{
                // Download metadata first. Do not fetch payload while awaiting file selection.
                params.setFlags(params.getFlags().and_(TorrentFlags.AUTO_MANAGED.inv())
                        .and_(TorrentFlags.PAUSED.inv()).or_(TorrentFlags.UPLOAD_MODE));
            }
            if(params.getName().isEmpty())params.setName(hash.toHex());
        }else{
            error_code ec=new error_code();
            params=new AddTorrentParams(libtorrent.load_torrent_file(metadata.getPath(),ec,new load_torrent_limits()));
            if(ec.value()!=0||params.getTorrentInfo()==null)throw new IOException("无效种子");
            info=params.getTorrentInfo();
            hash=info.infoHashes().getBest();
        }
        boolean addPublic=magnet&&extraTrackers&&canAddTrackers(source)
                &&(info==null||!info.isPrivate())&&params.getTrackers().isEmpty()&&params.peers().isEmpty();
        if(addPublic){
            List<String> urls=new ArrayList<>();
            for(String host:TRACKER_HOSTS)urls.add("https://"+host+"/announce");
            params.setTrackers(urls);
            params.setTrackerTiers(Arrays.asList(0,1,2));
        }
        params.setSavePath(dir.getAbsolutePath());
        int limit=rateLimit(job.limitBps);
        params.setDownloadLimit(limit);
        List<Choice> files=null;
        if(info!=null){
            files=plan(info,dir,choose,selected,job.externalTree);
            if(selected!=null)params.filePriorities(priorities(info,files));
        }
        // No fast-resume flags: libtorrent checks existing pieces against metadata before reuse.
        params.setFlags(params.getFlags().and_(TorrentFlags.NO_VERIFY_FILES.inv()));
        SettingsPack settings=new SettingsPack().connectionsLimit(128).listenInterfaces("0.0.0.0:0,[::]:0");
        settings.setEnableDht(info==null||!info.isPrivate());
        settings.setMaxMetadataSize(8*1024*1024);
        if(addPublic){
            settings.setBoolean(settings_pack.bool_types.announce_to_all_tiers.swigValue(),true);
        }
        settings.setEnableLsd(false);
        settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(),false);
        settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(),false);
        settings.setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(),true);
        SessionManager session=new SessionManager();
        BtStream stream=null;
        try{
            job.check();
            session.start(new SessionParams(settings));
            session.swig().async_add_torrent(params.swig());
            long began=System.nanoTime();
            boolean dhtSeen=false,peersSeen=false,connected=false;
            while(true){
                job.check();
                long elapsed=(System.nanoTime()-began)/1_000_000_000L;
                TorrentHandle h=session.find(hash);
                if(h==null||!h.isValid()){
                    if(elapsed>=20)throw new IOException("无法加载种子");
                }else{
                    int requested=rateLimit(job.limitBps);
                    if(requested!=limit){h.setDownloadLimit(requested);limit=requested;}
                    TorrentStatus status=h.status(true);
                    job.accountBt(status.totalPayloadDownload());
                    if(status.errorCode().getValue()!=0)throw new IOException(status.errorCode().getMessage());
                    long nodes=session.dhtNodes();
                    int known=status.listPeers(),online=status.numPeers();
                    if(!status.hasMetadata()){
                        if(!dhtSeen&&nodes>0&&known==0&&online==0)h.forceDHTAnnounce();
                        dhtSeen|=nodes>0;
                        peersSeen|=known>0;
                        connected|=online>0;
                        if(elapsed>=METADATA_TIMEOUT)throw new IOException(timeoutReason(dhtSeen,peersSeen,connected));
                    }else if(files==null){
                        info=h.torrentFile();
                        cacheInfo(info,metadata);
                        files=plan(info,dir,choose,selected,job.externalTree);
                        job.check();
                        if(selected!=null)h.prioritizeFiles(priorities(info,files));
                        h.unsetFlags(TorrentFlags.UPLOAD_MODE);
                        h.resume();
                        continue;
                    }
                    TorrentStatus.State state=status.state();
                    boolean checking=state==TorrentStatus.State.CHECKING_FILES||state==TorrentStatus.State.CHECKING_RESUME_DATA;
                    String phase=!status.hasMetadata()?"获取元数据":checking?"校验已有分片":"BT 下载";
                    job.phase=phase+" · "+elapsed+" 秒\nDHT "+nodes+" · 已知节点 "+known+
                            " · 已连接 "+online+" · 做种 "+status.numSeeds();
                    long done=status.totalWantedDone();
                    job.restoredBytes=Math.max(0,done-status.totalPayloadDownload());
                    job.done.set(done);job.total=status.totalWanted();
                    if(files!=null&&!checking&&(status.isSeeding()||status.isFinished())){
                        h.pause();
                        if(stream!=null)stream.quiesce();
                        List<File> results=new ArrayList<>();
                        for(Choice c:files)results.add(new File(dir,c.path));
                        session.stop();
                        for(int k=0;k<files.size();k++){
                            File f=results.get(k);
                            if(!f.getCanonicalPath().startsWith(dir.getCanonicalPath()+File.separator)
                                    ||!f.isFile()||f.length()!=files.get(k).size)throw new IOException("BT 文件校验异常");
                        }
                        job.check();
                        if(stream!=null){
                            stream.completed();
                            stream=null; // existing players own pinned descriptors until they close
                        }
                        return results;
                    }
                    if(taskId!=null&&stream==null&&files!=null&&!checking&&status.hasMetadata())
                        stream=BtStream.attach(taskId,h,info,dir,files);
                    if(stream!=null&&!checking)stream.refresh(job,h,status);
                }
                Thread.sleep(500);
            }
        }finally{
            if(stream!=null)stream.abort();
            session.stop();
        }
    }
}
