package io.github.spinor001.xiugou;

import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;
import org.jcodec.codecs.h264.H264Utils;
import org.jcodec.common.model.Size;

/**
 * Lossless AVC / ADTS remux for MPEG-TS. Android's TS extractor may return a
 * complete AAC PES as one sample, or fail to drain the last video access unit.
 * Keep each AAC frame, H.264 access unit, decode timestamp and presentation offset.
 */
final class TsMp4 {
    private static final int[] RATES={96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350};
    private static final int MAX_PES=16*1024*1024;
    private static final long WRAP=1L<<33;
    private final RandomAccessFile out;
    private final Transfer tx;
    private final Track video=new Track(false),audio=new Track(true);

    private TsMp4(RandomAccessFile file,Transfer tx){out=file;this.tx=tx;}
    private static void require(boolean ok)throws IOException{
        if(!ok)throw new IOException("TS 分片不完整或不支持此音视频编码");
    }
    static boolean matches(List<StreamManifest.Track> tracks)throws IOException{
        for(StreamManifest.Track track:tracks){
            try(RandomAccessFile in=new RandomAccessFile(track.parts.get(0).file,"r")){
                for(int i=0;i<3;i++){in.seek(188*i);if(in.read()!=0x47)return false;}
            }
        }
        return true;
    }
    static void write(Transfer tx,List<StreamManifest.Track> tracks,File file)throws IOException{
        try(RandomAccessFile out=new RandomAccessFile(file,"rw")){
            out.setLength(0);
            new TsMp4(out,tx).convert(tracks);
        }
    }
    private static int u16(byte[] b,int p){return (b[p]&255)*256+(b[p+1]&255);}
    private static long pts(byte[] b,int p){
        return ((long)(b[p]&14)<<29)|((long)u16(b,p+1)>>1<<15)|(u16(b,p+3)>>1);
    }
    private static final class Sample {
        long pos;
        int bytes,duration,ctts;
        boolean sync;
    }
    private final class Track {
        final boolean isAudio;
        final List<Sample> samples=new ArrayList<>();
        int scale=90000,width,height,channels,config;
        long first=-1,lastDts=-1,base,duration,delay;
        byte[] sps,pps;

        Track(boolean audio){isAudio=audio;}
        void sample(long pos,long pts,long dts,boolean sync)throws IOException{
            Sample s=new Sample();
            s.pos=pos;s.sync=sync;s.bytes=Math.toIntExact(out.getFilePointer()-pos);
            require(s.bytes>0&&samples.size()<1500000);
            if(first<0){first=pts;base=dts;}
            if(isAudio)s.duration=1024;
            else{
                if(lastDts>=0){
                    long delta=(dts-lastDts+WRAP)%WRAP;
                    require(delta>0&&delta<90000*60);
                    s.duration=(int)delta;
                    samples.get(samples.size()-1).duration=s.duration;
                }else s.duration=3750;
                long offset=(pts-dts+WRAP)%WRAP;
                require(offset<90000*60);
                s.ctts=(int)offset;
                lastDts=dts;
            }
            samples.add(s);
        }
        void aac(byte[] data,int p,int end,long pts)throws IOException{
            while(p<end){
                require(end-p>=7&&(data[p]&255)==255&&(data[p+1]&246)==240);
                int length=((data[p+3]&3)<<11)|((data[p+4]&255)<<3)|((data[p+5]&224)>>5);
                int header=(data[p+1]&1)==1?7:9;
                int index=(data[p+2]&60)>>2;
                require(length>header&&length<=end-p&&index<RATES.length&&(data[p+6]&3)==0);
                scale=RATES[index];channels=((data[p+2]&1)<<2)|((data[p+3]&192)>>6);
                int asc=(((data[p+2]&192)/64+1)<<11)|(index<<7)|(channels<<3);
                require(channels>0&&(config==0||config==asc));config=asc;
                long pos=out.getFilePointer();
                out.write(data,p+header,length-header);
                sample(pos,pts,pts,true);p+=length;
            }
        }
        private int nal(byte[] data,int p,int end){
            for(int i=p+2;i<end;i++)
                if(data[i]==1&&data[i-1]==0&&data[i-2]==0)return i+1;
            return end;
        }
        void avc(byte[] data,int start,int end,long pts,long dts)throws IOException{
            long pos=out.getFilePointer();
            boolean hasPicture=false,sync=false;
            for(int p=nal(data,start,end);p<end;){
                int next=nal(data,p,end),limit=next==end?end:next-3;
                while(limit>p&&data[limit-1]==0)limit--;
                require(limit>p);
                int type=data[p]&31;
                if(type==7||type==8){
                    require(limit-p<=65535);
                    byte[] value=Arrays.copyOfRange(data,p,limit);
                    byte[] old=type==7?sps:pps;
                    require(old==null||Arrays.equals(old,value));
                    if(type==7)sps=value;else pps=value;
                }else if(type==1||type==5||type==6){
                    out.writeInt(limit-p);out.write(data,p,limit-p);
                    hasPicture|=type!=6;sync|=type==5;
                }else if(type==9&&hasPicture)throw new IOException("TS 每个 PES 包含多个视频帧");
                p=next;
            }
            if(hasPicture)sample(pos,pts,dts,sync);
        }
        void finish(long origin)throws IOException{
            if(samples.isEmpty())return;
            if(!isAudio){
                require(sps!=null&&pps!=null&&sps.length>=4&&samples.get(0).sync);
                try{
                    Size size=H264Utils.getPicSize(H264Utils.readSPS(ByteBuffer.wrap(Arrays.copyOfRange(sps,1,sps.length))));
                    width=size.getWidth();height=size.getHeight();
                    require(width>0&&width<=16384&&height>0&&height<=16384);
                }catch(RuntimeException e){throw new IOException("无效的 H.264 参数",e);}
            }
            for(Sample s:samples)duration+=s.duration;
            delay=first-origin;
            require(delay>=0&&delay<90000*3600L&&duration<=0xffffffffL&&movieDuration()<=0xffffffffL);
        }
        long movieDuration(){return delay+(duration*90000+scale/2)/scale;}
    }
    private final class Pes extends ByteArrayOutputStream {
        final Track target;
        int pid=-1;
        Pes(Track target){this.target=target;}
        void drain()throws IOException{
            if(count==0)return;
            require(count>=14&&buf[0]==0&&buf[1]==0&&buf[2]==1);
            int length=u16(buf,4);
            int end=length==0?count:length+6;
            int offset=9+(buf[8]&255);
            int flags=buf[7]&192;
            require(end<=count&&offset<end&&(flags==128&&offset>=14||flags==192&&offset>=19));
            long t=pts(buf,9);
            if(target.isAudio)target.aac(buf,offset,end,t);
            else target.avc(buf,offset,end,t,flags==192?pts(buf,14):t);
            reset();
        }
    }
    private void read(StreamManifest.Track source)throws IOException{
        Pes v=new Pes(video),a=new Pes(audio);
        byte[] packet=new byte[188];
        int vCount=video.samples.size(),aCount=audio.samples.size();
        for(StreamManifest.Piece part:source.parts){
            tx.check();
            long length=part.file.length();require(length%188==0);
            try(DataInputStream in=new DataInputStream(new BufferedInputStream(new FileInputStream(part.file),65536))){
                for(long n=0;n<length;n+=188){
                    tx.check();in.readFully(packet);
                    require(packet[0]==0x47&&(packet[1]&128)==0);
                    if((packet[3]&192)!=0)throw new IOException(StreamManifest.DRM);
                    if((packet[3]&16)==0)continue;
                    int pid=u16(packet,1)&8191;
                    int p=(packet[3]&32)!=0?5+(packet[4]&255):4;
                    if(p>=188)continue;
                    if((packet[1]&64)!=0){
                        if(pid==v.pid)v.drain();
                        if(pid==a.pid)a.drain();
                        if(p+4<=188&&u16(packet,p)==0&&packet[p+2]==1){
                            int sid=packet[p+3]&255;
                            if(v.pid<0&&source.kind!=StreamManifest.Kind.AUDIO&&(sid&240)==224)v.pid=pid;
                            if(a.pid<0&&source.kind!=StreamManifest.Kind.VIDEO&&(sid&224)==192)a.pid=pid;
                        }
                    }
                    Pes pes=pid==v.pid?v:pid==a.pid?a:null;
                    if(pes!=null){require(pes.size()<=MAX_PES);pes.write(packet,p,188-p);}
                }
            }
        }
        v.drain();a.drain();
        boolean hasVideo=video.samples.size()>vCount,hasAudio=audio.samples.size()>aCount;
        require((hasVideo||hasAudio)&&(source.kind!=StreamManifest.Kind.VIDEO||hasVideo)
            &&(source.kind!=StreamManifest.Kind.AUDIO||hasAudio)&&(v.pid<0||hasVideo)&&(a.pid<0||hasAudio));
    }

    // ISO BMFF: 64-bit mdat and sample offsets, one sample per chunk. Build the
    // tables only after every final PES packet has been flushed and validated.
    private long box(String name)throws IOException{
        long at=out.getFilePointer();out.writeInt(0);out.writeBytes(name);return at;
    }
    private void end(long at)throws IOException{
        long next=out.getFilePointer();out.seek(at);out.writeInt(Math.toIntExact(next-at));out.seek(next);
    }
    private void ints(int... values)throws IOException{for(int i:values)out.writeInt(i);}
    private void matrix()throws IOException{ints(65536,0,0,0,65536,0,0,0,0x40000000);}
    private void convert(List<StreamManifest.Track> sources)throws IOException{
        long ftyp=box("ftyp");out.writeBytes("isom");out.writeInt(512);out.writeBytes("isomiso2avc1mp41");end(ftyp);
        long mdat=out.getFilePointer();out.writeInt(1);out.writeBytes("mdat");out.writeLong(0);
        for(StreamManifest.Track source:sources)read(source);
        long position=out.getFilePointer();out.seek(mdat+8);out.writeLong(position-mdat);out.seek(position);
        long origin=video.first<0?audio.first:audio.first<0?video.first:Math.min(video.first,audio.first);
        video.finish(origin);audio.finish(origin);
        long moov=box("moov"),mvhd=box("mvhd");
        ints(0,0,0,90000,(int)Math.max(video.movieDuration(),audio.movieDuration()),65536,0x1000000,0,0);
        matrix();ints(0,0,0,0,0,0,3);end(mvhd);
        if(!video.samples.isEmpty())track(video,1);
        if(!audio.samples.isEmpty())track(audio,2);
        end(moov);
    }
    private void track(Track t,int id)throws IOException{
        tx.check();
        long trak=box("trak"),tkhd=box("tkhd");
        ints(7,0,0,id,0,(int)t.movieDuration(),0,0,0,t.isAudio?0x1000000:0);
        matrix();ints(t.width<<16,t.height<<16);end(tkhd);
        long edts=box("edts"),elst=box("elst");
        ints(0,t.delay>0?2:1);
        if(t.delay>0)ints((int)t.delay,-1,65536);
        ints((int)(t.movieDuration()-t.delay),t.samples.get(0).ctts,65536);end(elst);end(edts);
        long mdia=box("mdia"),mdhd=box("mdhd");
        ints(0,0,0,t.scale,(int)t.duration,0x55c40000);end(mdhd);
        long hdlr=box("hdlr");ints(0,0);out.writeBytes(t.isAudio?"soun":"vide");
        ints(0,0,0);out.write(0);end(hdlr);
        long minf=box("minf");
        if(t.isAudio){long smhd=box("smhd");ints(0,0);end(smhd);}
        else{long vmhd=box("vmhd");ints(1,0,0);end(vmhd);}
        long dinf=box("dinf"),dref=box("dref");ints(0,1);
        long url=box("url ");ints(1);end(url);end(dref);end(dinf);
        long stbl=box("stbl");
        describe(t);runs(t,false);
        if(!t.isAudio){
            runs(t,true);
            int count=0;for(Sample s:t.samples)if(s.sync)count++;
            long stss=box("stss");ints(0,count);
            for(int i=0;i<t.samples.size();i++)if(t.samples.get(i).sync)out.writeInt(i+1);
            end(stss);
        }
        long stsc=box("stsc");ints(0,1,1,1,1);end(stsc);
        long stsz=box("stsz");ints(0,0,t.samples.size());
        for(Sample s:t.samples)out.writeInt(s.bytes);end(stsz);
        long co64=box("co64");ints(0,t.samples.size());
        for(Sample s:t.samples)out.writeLong(s.pos);end(co64);
        end(stbl);end(minf);end(mdia);end(trak);
    }
    private void runs(Track t,boolean composition)throws IOException{
        long at=box(composition?"ctts":"stts");
        ints(0,0);
        int prev=-1,n=0,entries=0;
        for(Sample s:t.samples){
            int current=composition?s.ctts:s.duration;
            if(n!=0&&prev!=current){ints(n,prev);entries++;n=0;}
            prev=current;n++;
        }
        ints(n,prev);end(at);
        long pos=out.getFilePointer();out.seek(at+12);out.writeInt(entries+1);out.seek(pos);
    }
    private void describe(Track t)throws IOException{
        long stsd=box("stsd");ints(0,1);
        long item=box(t.isAudio?"mp4a":"avc1");ints(0,1);
        if(t.isAudio){
            ints(0,0,t.channels<<16|16,0,t.scale<<16);
            long esds=box("esds");ints(0);
            out.write(new byte[]{3,25,0,2,0,4,17,64,21,0,0,0,0,0,0,0,0,0,0,0,5,2});
            out.writeShort(t.config);out.write(new byte[]{6,1,2});end(esds);
        }else{
            ints(0,0,0,0,t.width<<16|t.height,0x480000,0x480000,0);out.writeShort(1);
            out.write(new byte[32]);ints(0x0018ffff);
            long avcc=box("avcC");out.write(1);out.write(t.sps,1,3);out.write(255);out.write(225);
            out.writeShort(t.sps.length);out.write(t.sps);out.write(1);out.writeShort(t.pps.length);out.write(t.pps);
            end(avcc);
        }
        end(item);end(stsd);
    }
}
