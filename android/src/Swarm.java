package io.github.spinor001.xiugou;

import java.io.*;
import java.util.*;
import org.libtorrent4j.*;
import org.libtorrent4j.swig.*;


final class Swarm {
    static List<File> download(Transfer job,File dir,String magnet,byte[] data)throws Exception{
        job.phase="BT 初始化";
        SettingsPack settings=new SettingsPack().connectionsLimit(80).listenInterfaces("0.0.0.0:0,[::]:0");
        settings.setEnableDht(true);
        settings.setEnableLsd(false);
        settings.setBoolean(settings_pack.bool_types.enable_upnp.swigValue(),false);
        settings.setBoolean(settings_pack.bool_types.enable_natpmp.swigValue(),false);
        settings.setBoolean(settings_pack.bool_types.ssrf_mitigation.swigValue(),true);
        SessionManager session=new SessionManager();
        try{
            session.start(new SessionParams(settings));
            Sha1Hash hash;
            if(data==null){
                hash=AddTorrentParams.parseMagnetUri(magnet).getInfoHashes().getBest();
                session.download(magnet,dir,new torrent_flags_t());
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
            while(true){
                job.check();
                TorrentHandle h=session.find(hash);
                if(h==null||!h.isValid()){
                    if(System.nanoTime()-began>20000000000L)throw new IOException("无法加载种子");
                }else{
                    TorrentStatus status=h.status(true);
                    if(status.errorCode().getValue()!=0)throw new IOException(status.errorCode().getMessage());
                    job.phase=(status.hasMetadata()?"BT 下载":"获取元数据")+" · "+status.numPeers()+" 个节点";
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
