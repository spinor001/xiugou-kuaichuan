package io.github.spinor001.xiugou;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import org.jcodec.containers.mp4.MP4Util;
import org.jcodec.containers.mp4.boxes.*;
import org.jcodec.movtool.MP4Edit;
import org.jcodec.movtool.RelocateMP4Editor;

/** Keep the AAC priming samples for decoding, but exclude them from playback. */
final class Mp4Timing {
    private Mp4Timing(){}

    // MediaExtractor reports preroll as a negative first timestamp and an
    // encoder-delay in PCM samples. MediaMuxer requires nonnegative timestamps
    // and on some Android versions drops this edit when writing the new MP4.
    // Only inspect the flat MP4 we just generated, never the remote fragments.
    static void restore(File file,int samples,int rate,long durationUs)throws IOException{
        if(samples<=0||rate<=0||samples>rate)return;
        MP4Util.Atom moov=MP4Util.findFirstAtomInFile("moov",file);
        if(moov==null)throw new IOException("合并后的 MP4 缺少索引");
        // JCodec loads sample tables into memory. Keep very large files playable
        // with the platform muxer's original timing on memory-limited devices.
        if(moov.getHeader().getSize()>Math.min(12L<<20,Runtime.getRuntime().maxMemory()/24))return;
        new RelocateMP4Editor().relocate(file,new MP4Edit(){
            public void applyToFragment(MovieBox movie,MovieFragmentBox[] fragments){
                throw new IllegalArgumentException("MP4 输出格式错误");
            }
            public void apply(MovieBox movie){
                List<TrakBox> tracks=movie.getAudioTracks();
                if(tracks.size()!=1)return;
                TrakBox audio=tracks.get(0);
                if(audio.getEdits()!=null&&!audio.getEdits().isEmpty())return;
                long skip=Math.round((double)samples*audio.getTimescale()/rate);
                long span=Math.round((double)(audio.getMediaDuration()-skip)*movie.getTimescale()/audio.getTimescale());
                if(durationUs>0)span=Math.min(span,Math.round(durationUs*1e-6*movie.getTimescale()));
                if(skip<=0||span<=0||span>Integer.MAX_VALUE)return;
                audio.setEdits(Collections.singletonList(new Edit(span,skip,1f)));
                audio.setDuration(span);
                for(TrakBox track:movie.getTracks())span=Math.max(span,track.getDuration());
                movie.setDuration(span);
            }
        });
    }
}
