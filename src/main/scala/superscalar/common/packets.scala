package superscalar


// 这种写法可以导入trait
// 这样直接import common 就可以直接用里面的常量了
package object common extends
  superscalar.common.constants.ScalarOpConstants with
  superscalar.common.constants.ExcCauseConstants with
  superscalar.common.constants.RISCVConstants with
  superscalar.common.constants.IQType
{

}
