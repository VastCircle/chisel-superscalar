#!/usr/bin/env python3
"""Compile the full maintained wrapper against the frozen baseline interface.

The functional stub deliberately keeps DiffTest permanently backpressured.
It does not model the core; this checks platform wiring and clock ownership.
"""
import argparse
from pathlib import Path
import re
import subprocess

ap = argparse.ArgumentParser()
ap.add_argument('--simtop', type=Path, required=True)
ap.add_argument('--out', type=Path, required=True)
ap.add_argument('--wrapper', type=Path)
ap.add_argument('--mailbox', type=Path)
args = ap.parse_args()
root = Path(__file__).resolve().parents[2]
args.out.mkdir(parents=True, exist_ok=True)
source = args.simtop.read_text()
m = re.search(r'\bmodule SimTop\s*\(', source)
if m is None:
    raise SystemExit('Frozen SimTop interface is missing')
end = source.index(');', m.end())+2
header = source[m.start():end]
stub = '''`timescale 1ns/1ps
'''+header+'''
  reg tb_uart_valid = 0;
  reg [7:0] tb_uart_char = 0;
  assign difftest_clock_enable = 1'b0;
  assign difftest_uart_out_valid = tb_uart_valid;
  assign difftest_uart_out_ch = tb_uart_char;
endmodule
module BUFGCE #(parameter CE_TYPE = "SYNC")
  (input wire I, input wire CE, output wire O);
  reg enabled = 0;
  always @(negedge I) enabled <= CE;
  assign O = I & enabled;
endmodule
'''
(args.out/'interface_stub.sv').write_text(stub)
wrapper = args.wrapper or root/'tools/u280/difftest/U280DiffSoc.sv'
mailbox = args.mailbox or root/'tools/u280/difftest/U280PerfMailbox.sv'
text = re.sub(r'//[^\n]*', '', wrapper.read_text())
inputs = re.findall(r'\binput\s+wire\s*(?:\[\s*(\d+)\s*:\s*(\d+)\s*\]\s*)?(\w+)', text)
special = {'ref_clk':'ref_clk', 'reset':'reset', 'ref_reset':'ref_reset', 'perf_control':'control'}
ports = []
for high, low, name in inputs:
    width = abs(int(high)-int(low))+1 if high else 1
    ports.append('.'+name+'('+special.get(name, str(width)+"'b0")+')')
ports += ['.cpu_clk(cpu_clk)', '.perf_read_data(data)']
tb = '''`timescale 1ns/1ps
module wrapper_tb;
  reg ref_clk=0;
  always #10 ref_clk=~ref_clk;
  reg reset=1, ref_reset=1;
  reg [31:0] control=3;
  wire cpu_clk;
  wire [31:0] data;
  integer edges=0;
  integer snapshot;
  always @(posedge cpu_clk) edges=edges+1;
  U280DiffSoc dut ('''+',\n    '.join(ports)+''');
  initial begin #20000; $fatal(1,"wrapper test timeout"); end
  initial begin
    repeat(5) @(negedge ref_clk);
    ref_reset=0;
    repeat(6) @(negedge ref_clk);
    if(edges!=0) $fatal(1,"verification mode ignored permanent stream backpressure");
    control=7;
    repeat(8) @(negedge ref_clk);
    reset=0; control=4;
    repeat(4) @(negedge ref_clk);
    snapshot=edges;
    repeat(50) @(negedge ref_clk);
    if(edges-snapshot!=50) $fatal(1,"performance override not wired into actual CPU BUFGCE");
    @(negedge cpu_clk); dut.sim.tb_uart_valid=1; dut.sim.tb_uart_char="K";
    @(negedge cpu_clk); dut.sim.tb_uart_char=4;
    @(negedge cpu_clk); dut.sim.tb_uart_valid=0;
    repeat(6) @(negedge ref_clk);
    control=32'h00010004;
    repeat(4) @(negedge ref_clk);
    if(data[2:0]!=3'b011) $fatal(1,"completion/status not wired to BAR readout");
    control=32'h00020004;
    repeat(4) @(negedge ref_clk);
    if(data!=1) $fatal(1,"UART byte count did not reach mailbox");
    control=32'h01000004;
    repeat(4) @(negedge ref_clk);
    if(data[7:0]!="K") $fatal(1,"accepted UART data not connected to independent RAM");
    reset=1;control=3;
    repeat(8) @(negedge ref_clk);
    snapshot=edges;
    repeat(20) @(negedge ref_clk);
    if(edges!=snapshot) $fatal(1,"returning to verification mode did not restore gating");
    $display("PASS full baseline wrapper: clock override, UART, BAR readout and legacy gating");
    $finish;
  end
endmodule
'''
(args.out/'wrapper_tb.sv').write_text(tb)
command = ['iverilog','-g2012','-Wall','-s','wrapper_tb','-o',str(args.out/'wrapper.vvp'),
           str(args.out/'interface_stub.sv'),str(mailbox),
           str(wrapper),str(args.out/'wrapper_tb.sv')]
subprocess.run(command,check=True)
subprocess.run(['vvp',str(args.out/'wrapper.vvp')],check=True)
