package io.github.spinor001.xiugou;

import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

/** Feed adjacent TS or fragmented MP4 pieces to Android without a second concatenation file. */
final class StreamMuxer {
    private static final int MAX_SAMPLE=16*1024*1024;

    private static final class Sequence extends MediaDataSource {
        final List<StreamManifest.Piece> parts;
        final long[] offsets;
        final Transfer tx;
        RandomAccessFile current;
        int index=-1;
        Sequence(Transfer tx,StreamManifest.Track track){
            this.tx=tx;parts=track.parts;
            offsets=new long[parts.size()+1];
            for(int i=0;i<parts.size();i++)offsets[i+1]=Math.addExact(offsets[i],parts.get(i).file.length());
        }
        public long getSize(){return offsets[parts.size()];}
        public synchronized int readAt(long pos,byte[] buf,int offset,int length)throws IOException{
            if(length==0)return 0;
            if(pos<0||pos>=getSize())return -1;
            int piece=Arrays.binarySearch(offsets,pos);
            if(piece<0)piece=-piece-2;
            int copied=0;
            while(copied<length&&piece<parts.size()){
                tx.check();
                if(index!=piece){
                    close();current=new RandomAccessFile(parts.get(piece).file,"r");index=piece;
                }
                current.seek(pos-offsets[piece]);
                int n=(int)Math.min(length-copied,offsets[piece+1]-pos);
                current.readFully(buf,offset+copied,n);
                copied+=n;pos+=n;piece++;
            }
            return copied;
        }
        public synchronized void close()throws IOException{
            if(current!=null)current.close();
            current=null;index=-1;
        }
    }

    private static final class Input {
        final Sequence sequence;
        final StreamManifest.Track track;
        final MediaExtractor source=new MediaExtractor();
        int video=-1,audio=-1,videoOut=-1,audioOut=-1;
        long base,span;
        int videoFrames,audioFrames,encoderDelay,sampleRate;
        boolean adts;
        Input(Transfer tx,StreamManifest.Track track){
            this.track=track;sequence=new Sequence(tx,track);
        }
        void open(MediaMuxer mux)throws IOException{
            source.setDataSource(sequence);
            Map<UUID,byte[]> protection=source.getPsshInfo();
            if(protection!=null&&!protection.isEmpty())throw new IOException(StreamManifest.DRM);
            for(int i=0;i<source.getTrackCount();i++){
                MediaFormat format=source.getTrackFormat(i);
                String mime=format.getString(MediaFormat.KEY_MIME);
                if(mime==null)continue;
                if(video<0&&track.kind!=StreamManifest.Kind.AUDIO&&mime.startsWith("video/")){
                    video=i;
                    if(mux!=null)videoOut=mux.addTrack(format);
                    source.selectTrack(i);
                }else if(audio<0&&track.kind!=StreamManifest.Kind.VIDEO&&mime.startsWith("audio/")){
                    adts=format.containsKey(MediaFormat.KEY_IS_ADTS)&&format.getInteger(MediaFormat.KEY_IS_ADTS)==1;
                    if(adts)format.setInteger(MediaFormat.KEY_IS_ADTS,0);
                    if(track.kind==StreamManifest.Kind.AUDIO&&"audio/mp4a-latm".equals(mime)
                            &&format.containsKey(MediaFormat.KEY_ENCODER_DELAY)){
                        encoderDelay=format.getInteger(MediaFormat.KEY_ENCODER_DELAY);
                        sampleRate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    audio=i;
                    if(mux!=null)audioOut=mux.addTrack(format);
                    source.selectTrack(i);
                }else if(mux==null)source.selectTrack(i);
            }
            if(video<0&&audio<0)throw new IOException("分片中没有可封装的音视频轨道");
            base=source.getSampleTime();
        }
        long start(){
            if(track.startUs!=Long.MIN_VALUE)return track.startUs;
            return encoderDelay>0&&base<0?0:base;
        }
        long time(){return source.getSampleTrackIndex()<0?Long.MAX_VALUE:Math.max(0,source.getSampleTime()-base);}
        void copy(MediaMuxer mux,ByteBuffer buf,MediaCodec.BufferInfo info)throws IOException{
            int index=source.getSampleTrackIndex();
            int flags=source.getSampleFlags();
            if((flags&MediaExtractor.SAMPLE_FLAG_ENCRYPTED)!=0)throw new IOException(StreamManifest.DRM);
            buf.clear();
            int n=source.readSampleData(buf,0);
            if(n<=0)throw new IOException("分片样本不完整");
            int offset=0;
            if(index==audio&&adts&&n>=7&&(buf.get(0)&255)==255&&(buf.get(1)&0xf6)==0xf0){
                offset=(buf.get(1)&1)==1?7:9;
                if(n<=offset)throw new IOException("音频帧长度异常");
            }
            long pts=time();
            span=Math.max(span,pts);
            info.set(offset,n-offset,pts,(flags&MediaExtractor.SAMPLE_FLAG_SYNC)!=0?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
            if(mux!=null)mux.writeSampleData(index==video?videoOut:audioOut,buf,info);
            if(index==video)videoFrames++;
            if(index==audio)audioFrames++;
            source.advance();
        }
        void verify()throws IOException{
            if(video>=0&&videoFrames==0||audio>=0&&audioFrames==0)throw new IOException("合并时缺失音视频样本");
            if(track.durationUs>0&&span+Math.max(1500000,track.durationUs/20)<track.durationUs)
                throw new IOException("分片解码时长不足，无法完整合并");
        }
        void close(){
            source.release();
            try{sequence.close();}catch(IOException ignored){}
        }
    }
    private static boolean wholeMp4(StreamManifest.Track track)throws IOException{
        if(!track.completeFile)return false;
        try(RandomAccessFile in=new RandomAccessFile(track.parts.get(0).file,"r")){
            in.seek(4);
            return in.length()>=12&&in.readInt()==0x66747970; // ftyp
        }
    }
    static void write(Transfer tx,List<StreamManifest.Track> tracks,File output)throws IOException{
        if(TsMp4.matches(tracks)){TsMp4.write(tx,tracks,output);return;}
        List<Input> inputs=new ArrayList<>();
        MediaMuxer mux=null;
        try{
            // Keep a complete MP4 byte-for-byte, including all tracks, edit lists
            // and gapless audio. It still passes the encryption and sample checks.
            boolean whole=tracks.size()==1&&wholeMp4(tracks.get(0));
            if(!whole)mux=new MediaMuxer(output.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            for(StreamManifest.Track track:tracks){
                tx.check();
                Input input=new Input(tx,track);inputs.add(input);input.open(mux);
            }
            // Keep the offset between separately encoded audio and video.
            // A DASH timeline is authoritative even if the extractor normalizes it to zero.
            long origin=Long.MAX_VALUE;
            for(Input input:inputs)origin=Math.min(origin,input.start());
            for(Input input:inputs)input.base-=input.start()-origin;
            if(mux!=null)mux.start();
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            ByteBuffer buf=ByteBuffer.allocateDirect(512*1024);
            while(true){
                tx.check();
                Input current=null;
                long first=Long.MAX_VALUE;
                for(Input input:inputs){
                    long t=input.time();
                    if(t<first){first=t;current=input;}
                }
                if(current==null)break;
                long n=current.source.getSampleSize();
                if(n<0||n>MAX_SAMPLE)throw new IOException("媒体帧过大或不完整");
                if(n>buf.capacity())buf=ByteBuffer.allocateDirect((int)Math.min(MAX_SAMPLE,n*2));
                current.copy(mux,buf,info);
            }
            for(Input input:inputs)input.verify();
            if(whole){
                try(InputStream in=new FileInputStream(tracks.get(0).parts.get(0).file);
                    OutputStream out=new FileOutputStream(output)){
                    byte[] data=new byte[128*1024];
                    int n;
                    while((n=in.read(data))!=-1){tx.check();out.write(data,0,n);}
                }
            }else{
                mux.stop();mux.release();mux=null;
                for(Input input:inputs)if(input.encoderDelay>0&&input.base<0
                        &&input.start()<=0&&input.sampleRate>0){
                    tx.check();
                    Mp4Timing.restore(output,input.encoderDelay,input.sampleRate,input.track.durationUs);
                }
            }
        }catch(RuntimeException ex){
            throw new IOException("系统不支持此分片格式或编码，无法合并 MP4",ex);
        }finally{
            for(Input input:inputs)input.close();
            if(mux!=null)try{mux.release();}catch(RuntimeException ignored){}
        }
    }
}
