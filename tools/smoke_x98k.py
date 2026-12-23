
"""Smoke test V2 using its existing TV remote controls. Does not edit the production application."""
import argparse
import hashlib
import json
import struct
import subprocess
import time
import re
import xml.etree.ElementTree as ET
from pathlib import Path
from benchmark_x98k import APP, PRODUCTION, ACTIVITY, GRID

def main():
    p=argparse.ArgumentParser()
    p.add_argument('--adb',default='adb');p.add_argument('--serial',required=True)
    p.add_argument('--output',type=Path,required=True)
    p.add_argument('--input',default='IMAGE_READER')
    p.add_argument('--fence',action='store_true');p.add_argument('--cache',action='store_true')
    p.add_argument('--msaa',type=int,default=4)
    p.add_argument('--alternate',type=Path)
    a=p.parse_args()
    adb=[a.adb,'-s',a.serial]
    def run(*t,inp=None):
        return subprocess.run(adb+list(t),input=inp,stdout=subprocess.PIPE,stderr=subprocess.PIPE,check=True,timeout=20).stdout
    def sh(s):return run('shell',s).decode('utf8','replace').strip()
    def key(k):sh('input keyevent '+str(k))
    def playing():
        data=run('exec-out','run-as',APP,'cat','files/player-performance.jsonl')
        return [json.loads(x) for x in data.splitlines()[:-1]][-1]['last_latched_timestamp_ns']
    settings=run('exec-out','run-as',PRODUCTION,'cat',GRID)
    assert settings
    results={}
    try:
        sh('am force-stop '+APP)
        run('shell','-T',"run-as "+APP+" sh -c 'cat > "+GRID+"'",inp=settings)
        # Set IJK only for the isolated package; ordinary keys stay available.
        launch=f'am start -W -n {APP}/{ACTIVITY} --ez performance true --ez test_ijk true --es video_input {a.input} ' \
               f'--ei msaa {a.msaa} --ez gpu_fence {str(a.fence).lower()} --ez texture_cache {str(a.cache).lower()}'
        assert 'Status: ok' in sh(launch)
        time.sleep(5)
        first=playing()
        key(85);time.sleep(2);paused=playing();time.sleep(2);held=playing()
        key(85);time.sleep(3);resumed=playing()
        results['pause_resume']=bool(isinstance(first,int) and paused==held and isinstance(resumed,int) and resumed>held)
        # F1 twice exercises the isolated overlay; F2 enters edit mode. Move one point and save.
        key(131);key(131);key(132);key(22);time.sleep(2)
        changed=run('exec-out','run-as',APP,'cat',GRID)
        results['edit_grid_saves_63_points']=changed!=settings and len(json.loads(changed)['points'])==63
        try:
            key(66);time.sleep(.6)
            ui='/data/local/tmp/amp-v2-smoke-ui.xml'
            sh('uiautomator dump --compressed '+ui)
            doc=ET.fromstring(sh('cat '+ui));sh('rm -f '+ui)
            def center(node):
                x,y,r,b=map(int,re.findall(r'\d+',node.attrib['bounds']))
                return f'{(x+r)//2} {(y+b)//2}'
            edit=next(e for e in doc.iter('node') if e.attrib.get('class')=='android.widget.EditText')
            apply=next(e for e in doc.iter('node') if e.attrib.get('resource-id')=='android:id/button1')
            sh('input tap '+center(edit))
            key(123);sh('input keyevent '+' '.join(['67']*45))
            point=json.loads(changed)['points'][31]
            val=0.82 if abs(point['brightness']-0.82)>0.02 else 0.91
            payload=','.join(str(point[n]) for n in ('x','y','u','v'))+','+str(val)
            sh('input text '+payload)
            # The software keyboard can move the dialog. Read its current coordinates.
            sh('uiautomator dump --compressed '+ui)
            doc=ET.fromstring(sh('cat '+ui));sh('rm -f '+ui)
            apply=next(e for e in doc.iter('node') if e.attrib.get('resource-id')=='android:id/button1')
            sh('input tap '+center(apply));time.sleep(1)
            maybe=run('exec-out','run-as',APP,'cat',GRID)
            results['brightness_save']=abs(json.loads(maybe)['points'][31]['brightness']-val)<0.001
            changed=maybe
        except (subprocess.CalledProcessError,subprocess.TimeoutExpired,StopIteration,ValueError,ET.ParseError):
            results['brightness_save']='not_verified'
        # Recreate the Activity with edit mode off before testing transport.
        sh('am force-stop '+APP)
        assert 'Status: ok' in sh(launch)
        time.sleep(5)
        # STOP then PLAY_PAUSE. Existing application has a single repeat-one asset, not a playlist.
        key(86);time.sleep(2);stopped=playing();time.sleep(2);stop_held=playing()
        key(85);time.sleep(3);restarted=playing()
        results['stop_then_restart']=bool(stopped==stop_held and isinstance(restarted,int) and restarted!=stop_held)
        sh('am force-stop '+APP); assert 'Status: ok' in sh(launch);time.sleep(5)
        results['activity_restart_restores_grid']=run('exec-out','run-as',APP,'cat',GRID)==changed and isinstance(playing(),int)
        if a.alternate:
            sh('am force-stop '+APP)
            sh('run-as '+APP+' mkdir -p files/testclips')
            remote='/data/local/tmp/amp-v2-smoke-alternate.mp4'
            try:
                run('push',str(a.alternate),remote)
                sh('run-as '+APP+' cp '+remote+' files/testclips/alternate.mp4')
            finally:
                sh('rm -f '+remote)
            assert 'Status: ok' in sh(launch+' --es test_clip alternate.mp4')
            time.sleep(5)
            alt=run('exec-out','run-as',APP,'cat','files/player-performance.jsonl').decode()
            results['alternate_4k30_clip']=bool('frame-rate=30' in alt and isinstance(playing(),int))
    finally:
        sh('am force-stop '+APP)
        # Restore the test copy, and never write production preferences.
        run('shell','-T',"run-as "+APP+" sh -c 'cat > "+GRID+"'",inp=settings)
        sh('am start -W -n '+PRODUCTION+'/'+ACTIVITY)
        results['production_grid_unchanged']=run('exec-out','run-as',PRODUCTION,'cat',GRID)==settings
        a.output.parent.mkdir(parents=True,exist_ok=True)
        a.output.write_text(json.dumps(results,indent=2),encoding='utf8')
        print(json.dumps(results),flush=True)

if __name__=='__main__':main()
