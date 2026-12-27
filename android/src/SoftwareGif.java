package io.github.spinor001.xiugou;

import java.io.*;
import java.util.*;
import org.jcodec.api.FrameGrab;
import org.jcodec.api.PictureWithMetadata;
import org.jcodec.common.io.NIOUtils;
import org.jcodec.common.io.SeekableByteChannel;
import org.jcodec.common.model.ColorSpace;
import org.jcodec.common.model.Picture;
import org.jcodec.scale.ColorUtil;

/** Fallback for X H.264 containers that the device's MediaExtractor cannot open. */
final class SoftwareGif {
    static void write(File file,File gif,Transfer t)throws IOException {
        if(file.length()>32*1024*1024)throw new IOException("动图过大，已保留原文件");
        try(SeekableByteChannel in=NIOUtils.readableChannel(file);
            BufferedOutputStream out=new BufferedOutputStream(new FileOutputStream(gif))) {
            FrameGrab reader=FrameGrab.createFrameGrab(in);
            long ms=Math.round(reader.getVideoTrack().getMeta().getTotalDuration()*1000);
            if(ms<100||ms>30000)throw new IOException("仅支持 0.1 至 30 秒的 GIF 副本");
            int count=Math.min(Math.min(180,reader.getVideoTrack().getMeta().getTotalFrames()),
                               Math.max(2,(int)Math.round(ms*.012)));
            if(count<2)throw new IOException("未找到动图帧");
            int side=Math.min(320,(int)Math.sqrt(5000000./count));
            // Decode in coding order and select in presentation order (H.264 B frames).
            int[][] samples=new int[count][];
            double[] distances=new double[count];
            Arrays.fill(distances,Double.MAX_VALUE);
            int w=0,h=0;
            for(int k=0;;k++){
                t.check();
                PictureWithMetadata f=reader.getNativeFrameWithMetadata();
                if(f==null)break;
                if(k>=1800)throw new IOException("动图帧数过多");
                double time=f.getTimestamp()*1000*count/ms;
                int n=Math.min(count-1,Math.max(0,(int)Math.round(time)));
                if(Math.abs(time-n)>=distances[n])continue;
                t.phase="动图兼容解码 · "+(n+1)+"/"+count;
                Picture p=f.getPicture().cropped();
                int sw=p.getWidth(),sh=p.getHeight();
                if(sw<=0||sh<=0||(long)sw*sh>2073600)throw new IOException("动图分辨率超过限制");
                double scale=Math.min(1,side/(double)Math.max(sw,sh));
                w=Math.max(1,(int)Math.round(sw*scale));
                h=Math.max(1,(int)Math.round(sh*scale));
                Picture rgb=Picture.create(sw,sh,ColorSpace.RGB);
                ColorUtil.getTransform(p.getColor(),ColorSpace.RGB).transform(p,rgb);
                byte[] data=rgb.getPlaneData(0);
                int[] pixels=new int[w*h];
                for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                    int j=3*((y*sh/h)*sw+x*sw/w);
                    pixels[y*w+x]=0xff000000|((data[j]+128)<<16)|((data[j+1]+128)<<8)|(data[j+2]+128);
                }
                samples[n]=pixels;
                distances[n]=Math.abs(time-n);
            }
            if(w==0)throw new IOException("无法解码");
            GifCopy.Encoder encoder=new GifCopy.Encoder(out,w,h);
            int[] last=null;
            for(int[] pixels:samples)if(pixels!=null){last=pixels;break;}
            for(int k=0;k<count;k++){
                t.check();
                t.phase="生成 GIF 副本 · "+(k+1)+"/"+count;
                if(samples[k]!=null)last=samples[k];
                if(last.length!=w*h)throw new IOException("帧尺寸变化");
                encoder.frame(last,GifCopy.delay(k,ms,count));
            }
            encoder.end();
        }catch(IOException ex){throw ex;}
        catch(Exception|LinkageError ex){throw new IOException("设备无法解码这种动图",ex);}
    }
}
