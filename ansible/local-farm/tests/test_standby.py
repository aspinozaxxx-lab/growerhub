import sys
import subprocess
import tempfile
import unittest
from contextlib import ExitStack
from pathlib import Path
from unittest.mock import patch
from urllib.error import URLError

sys.path.insert(0,str(Path(__file__).resolve().parents[1]))
import standby


class StandbyTest(unittest.TestCase):
    def setUp(self):
        stack=ExitStack()
        self.addCleanup(stack.close)
        self.trace=[]
        self.job=dict(farm=8,generation="e6cab90c-77db-4720-b878-7488a9eef23f",
                      revision=4,epoch=1,stage="local",native=True,announced=True,lastGood=10)
        self.state=dict(good=True,mode="reliability",authority="local",autonomy=False,revision=4,sync=0,dbTime=117,safe_install=True,boards=["GROVIKA_123ABC"])
        def persist(job,stage,**changes):
            self.trace.append(stage)
            job.update(changes,stage=stage)
        def remote(job,action,book=None):
            self.trace.append("site/"+action)
            if action=="probe": return {"epoch":1,"phase":"local"}
            return {"epoch":job["epoch"],"phase":{"assume":"cloud","renew":"cloud","close":"closed","home":"local"}[action],"leaseSeconds":30,"runtime":{"v":1}}
        self.remote=stack.enter_context(patch.object(standby,"remote",side_effect=remote))
        stack.enter_context(patch.object(standby,"persist",side_effect=persist))
        stack.enter_context(patch.object(standby,"fence",side_effect=lambda j,r:self.trace.append("route/"+r)))
        stack.enter_context(patch.object(standby,"native",side_effect=lambda shut:self.trace.append("mqtt/"+str(shut))))
        stack.enter_context(patch.object(standby,"exclusive",return_value=True))
        stack.enter_context(patch.object(standby,"ready_proxy",return_value=True))
        stack.enter_context(patch.object(standby.app,"config",return_value={"LOCAL_LAN_IP":"192.168.1.1"}))
        self.blocked=stack.enter_context(patch.object(standby,"blocked",return_value=False))
        self.book=stack.enter_context(patch.object(standby,"prepare_book",return_value={"v":1}))
        stack.enter_context(patch.object(standby,"restore_book",return_value=120))
        self.sql=stack.enter_context(patch.object(standby,"local_sql",return_value=""))

    def test_internet_loss_leaves_home_in_charge(self):
        self.remote.side_effect=URLError("disconnected")
        self.job["nextIngressCheck"]=10000
        standby.watch(self.job,self.state,9000)
        self.remote.assert_not_called()
        self.assertEqual(self.job["stage"],"local")
        self.state["good"]=False
        with self.assertRaises(URLError): standby.watch(self.job,self.state,9100)
        self.assertEqual(self.job["stage"],"local")
        self.assertNotIn("route/fenced",self.trace)

    def test_second_outage_restores_local_lights_and_holds_water_until_history(self):
        for stage in ("cloud","returning","reconcile"):
            with self.subTest(stage=stage):
                self.trace.clear()
                job=dict(self.job,stage=stage,cloudSeen=100,recoveryContact=115,since=115)
                self.remote.side_effect=URLError("offline")
                self.sql.return_value="8"
                standby.watch(job,self.state,180)
                self.assertEqual(job["stage"],"island-start")
                standby.watch(job,self.state,186)
                self.assertEqual(self.trace[-3:],["mqtt/False","route/local","island"])
                self.assertIn("standby_water_ready=false",self.sql.call_args.args[1])
                standby.watch(job,self.state,192)
                self.assertEqual(job["stage"],"island")
                self.remote.side_effect=lambda j,a: {"phase":{"probe":"cloud","close":"closed","home":"local"}[a],"epoch":1,"runtime":{"v":1}}
                online=dict(self.state,sync=200)
                standby.watch(job,online,200)
                self.assertEqual(job["stage"],"reconcile")
                standby.watch(job,online,205)
                self.assertEqual(job["stage"],"local")

    def test_native_ingress_survives_address_assignment_after_boot(self):
        with tempfile.TemporaryDirectory() as directory:
            units=Path(directory)
            path=units / standby.SOCKET
            path.write_text("[Socket]\nListenStream=192.168.1.1:8883\n")
            closed=units/"closed"
            with patch.object(standby,"UNITS",units), patch.object(standby,"NATIVE_CLOSED",closed), \
                    patch.object(standby,"unit") as unit, \
                    patch.object(standby.app,"atomic",side_effect=lambda p,data,mode:p.write_bytes(data)):
                standby.install_proxy("192.168.1.1")
                self.assertIn("FreeBind=yes",path.read_text())
                self.assertEqual([x.args for x in unit.call_args_list],[("daemon-reload",),("start",standby.SOCKET)])
                closed.touch()
                unit.reset_mock()
                standby.install_proxy("192.168.1.1")
                unit.assert_not_called()

    def test_unavailable_runtime_allows_zigbee_with_water_held(self):
        self.book.side_effect=subprocess.TimeoutExpired("psql",5)
        standby.watch(self.job,dict(self.state,good=False),100)
        self.assertEqual(self.job["stage"],"cloud")
        self.assertEqual(self.remote.call_args.args[1:],("assume",None))

    def test_planned_cloud_control_persists_without_home_or_wan(self):
        parked=dict(self.state,authority="cloud",mode="cloud",revision=5,handoff=None,handoffRoute=None)
        with patch.object(standby.app,"load",return_value={"owner":"local"}):
            standby.watch(self.job,dict(self.state,handoff="move",handoffRoute=None),110)
            self.assertEqual(self.trace,[])
            standby.watch(self.job,dict(self.state,handoff="move",handoffRoute="cloud"),116)
            self.assertEqual(self.trace,["route/cloud","parked"])
            standby.watch(self.job,parked,122)
            self.assertEqual(self.job["stage"],"parked")
            standby.watch(self.job,None,1000)
            standby.watch(self.job,dict(parked,handoff="return",handoffRoute="local"),1060)
            self.assertEqual(self.trace[-2:],["mqtt/False","route/local"])
            standby.watch(self.job,dict(self.state,revision=6),1070)
            self.assertEqual(self.job["stage"],"local")
            self.remote.assert_not_called()

    def test_updater_distinguishes_parked_cloud_from_temporary_takeover(self):
        with tempfile.TemporaryDirectory() as directory:
            folder=Path(directory)
            (folder/"standby-8.json").write_text('{"owner":"cloud"}')
            with patch.object(standby.app,"STATE",folder), patch.object(standby.app,"sql",side_effect=["t","f","f"]):
                with self.assertRaisesRegex(ValueError,"standby"):
                    standby.app.require_idle_transfer("test")
            with patch.object(standby.app,"STATE",folder), patch.object(standby.app,"sql",side_effect=["t","f","t"]):
                standby.app.require_idle_transfer("test")

    def test_autonomy_makes_no_cloud_requests(self):
        for state in (dict(self.state,mode="autonomous"),dict(self.state,autonomy=True)):
            standby.watch(self.job,state,9000)
        self.blocked.return_value=True
        standby.watch(self.job,None,9500)
        self.remote.assert_not_called()

    def test_failure_fences_then_grants_and_returns_after_sync(self):
        self.state["good"]=False
        standby.watch(self.job,self.state,100)
        self.assertEqual(self.trace,["site/probe","asking","route/fenced","mqtt/True","site/assume","cloud","route/cloud"])
        standby.watch(self.job,self.state,106)
        self.assertEqual(self.trace[-2:],["site/renew","route/cloud"])
        self.state["good"]=True
        standby.watch(self.job,self.state,117)
        self.assertEqual(self.job["stage"],"cloud")
        self.state["sync"]=118
        standby.watch(self.job,self.state,118)
        self.assertEqual(self.trace[-5:],["returning","route/fenced","site/close","mqtt/False","reconcile"])
        standby.watch(self.job,self.state,118)
        self.assertEqual(self.job["stage"],"reconcile")
        self.state["sync"]=121
        standby.watch(self.job,self.state,124)
        self.assertEqual(self.trace[-3:],["site/home","route/local","local"])


if __name__=="__main__":
    unittest.main()
