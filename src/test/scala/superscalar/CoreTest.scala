package superscalar

import chisel3._
import chiseltest._
import org.scalatest.flatspec.AnyFlatSpec

class CoreTest extends AnyFlatSpec with ChiselScalatestTester {
  behavior of "SuperscalarCore"
  
  implicit val config = SuperscalarConfig()
  
  it should "fetch and execute simple instructions" in {
    test(new SuperscalarCoreWithMem) { dut =>
      // 重置
      dut.reset.poke(true.B)
      dut.clock.step(5)
      dut.reset.poke(false.B)
      
      // 运行一些周期
      for (i <- 0 until 50) {
        dut.clock.step(1)
        
        val pc = dut.io.debug.pc.peek().litValue
        println(f"Cycle $i: PC = 0x${pc}%x")
        
        // 检查提交
        for (j <- 0 until config.commitWidth) {
          if (dut.io.debug.commitValid(j).peek().litToBoolean) {
            val commitPC = dut.io.debug.commitPC(j).peek().litValue
            println(f"  Commit[$j]: PC = 0x${commitPC}%x")
          }
        }
      }
    }
  }
}

