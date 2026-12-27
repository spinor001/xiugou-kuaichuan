package io.github.spinor001.xiugou;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import java.io.*;
import java.util.Arrays;

/** An optional small, silent GIF copy. The downloaded MP4 is never modified. */
final class GifCopy {
    static void convert(File mp4,File gif,Transfer t)throws IOException {
        t.check();
        if(!gif.createNewFile())throw new IOException("GIF 文件已存在");
        boolean ok=false;
        try {
            try{hardware(mp4,gif,t);}
            catch(IOException|RuntimeException e){
                t.check();
                SoftwareGif.write(mp4,gif,t);
            }
            t.check();
            ok=true;
        }finally{
            if(!ok)gif.delete();
        }
    }

    private static void hardware(File mp4,File gif,Transfer t)throws IOException {
        try(MediaMetadataRetriever reader=new MediaMetadataRetriever();
            BufferedOutputStream out=new BufferedOutputStream(new FileOutputStream(gif))) {
            try(FileInputStream in=new FileInputStream(mp4)){reader.setDataSource(in.getFD(),0,mp4.length());}
            String duration=reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            if(duration==null)throw new IOException("系统无法读取动图时长");
            long ms=Long.parseLong(duration);
            if(ms<100||ms>30000)throw new IOException("仅支持 0.1 至 30 秒的 GIF 副本");
            int count=Math.min(180,Math.max(2,(int)Math.round(ms*.012)));
            String frames=reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT);
            if(frames!=null && Long.parseLong(frames)>1)count=(int)Math.min(count,Long.parseLong(frames));
            int maxSide=Math.min(320,(int)Math.sqrt(9000000./count));
            Encoder encoder=null;
            int[] pixels=null;
            for(int i=0;i<count;i++){
                t.check();
                t.phase="生成 GIF 副本 · "+(i+1)+"/"+count;
                Bitmap frame=reader.getScaledFrameAtTime(ms*1000*i/count,
                        MediaMetadataRetriever.OPTION_CLOSEST,maxSide,maxSide);
                if(frame==null)throw new IOException("无法解码动图");
                try {
                    int w=frame.getWidth(),h=frame.getHeight();
                    if(w>maxSide||h>maxSide)throw new IOException("动图帧过大");
                    if(encoder==null){
                        encoder=new Encoder(out,w,h);
                        pixels=new int[w*h];
                    }
                    if(w!=encoder.width||h!=encoder.height)throw new IOException("画面尺寸发生变化");
                    frame.getPixels(pixels,0,w,0,0,w,h);
                }finally{frame.recycle();}
                t.check();
                encoder.frame(pixels,delay(i,ms,count));
            }
            encoder.end();
        }
    }

    // Distribute rounding over the animation so the end stays within 5 ms.
    static int delay(int i,long ms,int n){
        return (int)(Math.round((i+1)*ms/(10.*n))-Math.round(i*ms/(10.*n)));
    }

    /** GIF89a with a per-frame median-cut palette, no frame history in memory. */
    static final class Encoder {
        final OutputStream out;
        final int width,height;
        private final int[] freq=new int[32768], colors=new int[32768];
        private final int[] red=new int[32768],green=new int[32768],blue=new int[32768];
        private final byte[] index=new byte[32768], palette=new byte[768];
        private final int[] keys=new int[8192],values=new int[8192];
        private int buf,bits,size;
        private final byte[] block=new byte[255];

        Encoder(OutputStream stream,int w,int h)throws IOException {
            out=stream;width=w;height=h;
            out.write("GIF89a".getBytes("US-ASCII"));
            word(w);word(h);
            out.write(0x70);word(0);
            out.write(0x21);out.write(0xff);out.write(11);
            out.write("NETSCAPE2.0".getBytes("US-ASCII"));
            out.write(3);out.write(1);word(0);out.write(0);
        }

        private void word(int n)throws IOException{out.write(n);out.write(n>>8);}
        void end()throws IOException{out.write(0x3b);}

        private static int key(int c){
            return ((c>>9)&0x7c00)|((c>>6)&0x3e0)|((c>>3)&31);
        }

        // Partition non-empty cells of the 5-bit/channel histogram, prioritizing
        // the channel with the largest spread. Leaf colors use full precision.
        private void split(int a,int b,int slot,int budget){
            if(budget==1||a+1==b){
                int n=0,r=0,g=0,bl=0;
                for(int i=a;i<b;i++){
                    int k=colors[i];index[k]=(byte)slot;
                    n+=freq[k];r+=red[k];g+=green[k];bl+=blue[k];
                }
                palette[slot*3]=(byte)((r+n/2)/n);
                palette[slot*3+1]=(byte)((g+n/2)/n);
                palette[slot*3+2]=(byte)((bl+n/2)/n);
                return;
            }
            int axis=0,range=-1;
            for(int shift=0;shift<=10;shift+=5){
                int low=31,high=0;
                for(int i=a;i<b;i++){
                    int v=(colors[i]>>shift)&31;
                    low=Math.min(low,v);high=Math.max(high,v);
                }
                if(high-low>=range){range=high-low;axis=shift;}
            }
            int[] hist=new int[32];
            int total=0;
            for(int i=a;i<b;i++){
                int k=colors[i];
                hist[(k>>axis)&31]+=freq[k];total+=freq[k];
            }
            int cut=1,left=0,best=total;
            for(int i=0;i<31;i++){
                left+=hist[i];
                int diff=Math.abs(total-2*left);
                if(diff<best){best=diff;cut=i+1;}
            }
            int mid=a;
            for(int i=a;i<b;i++)if(((colors[i]>>axis)&31)<cut){
                int v=colors[mid];colors[mid++]=colors[i];colors[i]=v;
            }
            int half=budget/2;
            int first=Math.min(mid-a,Math.max(half,budget-(b-mid)));
            split(a,mid,slot,first);
            split(mid,b,slot+first,budget-first);
        }

        private void code(int value,int width)throws IOException {
            buf|=value<<bits;
            bits+=width;
            while(bits>=8){
                block[size++]=(byte)buf;
                buf>>>=8;bits-=8;
                if(size==255)flush();
            }
        }

        private void flush()throws IOException{
            if(size>0){out.write(size);out.write(block,0,size);size=0;}
        }

        void frame(int[] pixels,int delay)throws IOException {
            Arrays.fill(freq,0);
            Arrays.fill(palette,(byte)0);
            int n=0;
            for(int c:pixels){
                int k=key(c);
                if(freq[k]++==0){colors[n++]=k;red[k]=green[k]=blue[k]=0;}
                red[k]+=(c>>16)&255;green[k]+=(c>>8)&255;blue[k]+=c&255;
            }
            split(0,n,0,Math.min(n,256));
            out.write(0x21);out.write(0xf9);out.write(4);out.write(4);word(delay);word(0);
            out.write(0x2c);word(0);word(0);word(width);word(height);out.write(0x87);
            out.write(palette);out.write(8);
            Arrays.fill(keys,-1);
            int prefix=index[key(pixels[0])]&255,next=258,widthBits=9;
            code(256,widthBits);
            for(int i=1;i<pixels.length;i++){
                int symbol=index[key(pixels[i])]&255;
                int pair=(prefix<<8)|symbol,slot=(pair*0x9e3779b9)>>>19;
                while(keys[slot]>=0&&keys[slot]!=pair)slot=(slot+1)&8191;
                if(keys[slot]==pair){prefix=values[slot];continue;}
                code(prefix,widthBits);
                if(next==4096){
                    code(256,widthBits);
                    Arrays.fill(keys,-1);
                    next=258;widthBits=9;
                }else{
                    if(next==(1<<widthBits))widthBits++;
                    keys[slot]=pair;values[slot]=next++;
                }
                prefix=symbol;
            }
            code(prefix,widthBits);
            if(next==(1<<widthBits)&&widthBits<12)widthBits++;
            code(257,widthBits);
            if(bits>0){block[size++]=(byte)buf;buf=bits=0;}
            flush();out.write(0);
        }
    }
}
