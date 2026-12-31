package io.github.spinor001.xiugou;

import java.util.*;

/** Immutable display snapshot. HTTP reads always recheck the live handle instead of trusting this cache. */
final class BtProgress {
    private final BitSet pieces;
    final int width,online,seeds;

    BtProgress(BitSet verified,int width,int online,int seeds){
        this.pieces=(BitSet)verified.clone();this.width=width;this.online=online;this.seeds=seeds;
    }
    int nextMissing(int first){return pieces.nextClearBit(first);}

    static final class FileView {
        final float[] ranges;
        final int percent;
        final long verified;
        FileView(long bytes,long size,float[] ranges){
            verified=bytes;percent=bytes==size?100:Math.min(99,(int)(bytes*100d/size));
            this.ranges=ranges;
        }
    }

    FileView view(long offset,long size){
        long end=offset+size;
        int first=(int)(offset/width),last=(int)((end-1)/width);
        long bytes=0;
        float[] ranges=new float[8];
        int n=0;
        for(int p=pieces.nextSetBit(first);p>=0&&p<=last;){
            int after=pieces.nextClearBit(p);
            long left=Math.max(offset,(long)p*width)-offset;
            long right=Math.min(end,(long)after*width)-offset;
            bytes+=right-left;
            // Skip sub-pixel islands on very fragmented torrents. Never bridge unverified gaps.
            if(n<1024&&(last-first<512||(right-left)*1024d>=size)){
                if(n==ranges.length)ranges=Arrays.copyOf(ranges,n*2);
                ranges[n++]=(float)((double)left/size);
                ranges[n++]=(float)((double)right/size);
            }
            p=pieces.nextSetBit(after);
        }
        return new FileView(bytes,size,Arrays.copyOf(ranges,n));
    }

    long contiguous(long offset,long size,long at){
        if(at<0||at>=size)return 0;
        long start=offset+at;
        int first=(int)(start/width);
        return Math.max(0,Math.min(offset+size,(long)pieces.nextClearBit(first)*width)-start);
    }
}
