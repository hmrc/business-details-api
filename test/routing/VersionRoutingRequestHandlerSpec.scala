/*
 * Copyright 2025 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package routing

import api.controllers.RequestContext.CorrelationIdKey
import api.models.errors.{InvalidAcceptHeaderError, UnsupportedVersionError}
import config.MockAppConfig
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.util.ByteString
import org.scalatest.Inside
import org.scalatestplus.play.guice.GuiceOneAppPerSuite
import play.api.http.{HttpConfiguration, HttpErrorHandler, HttpFilters}
import play.api.libs.json.Json
import play.api.libs.streams.Accumulator
import play.api.mvc.*
import play.api.routing.Router
import play.api.test.FakeRequest
import play.api.test.Helpers.*
import support.UnitSpec
import utils.MockIdGenerator

import scala.concurrent.Future

class VersionRoutingRequestHandlerSpec extends UnitSpec with Inside with MockAppConfig with MockIdGenerator with GuiceOneAppPerSuite {
  test =>

  implicit private val actorSystem: ActorSystem = ActorSystem("test")
  val actionBuilder: DefaultActionBuilder       = app.injector.instanceOf[DefaultActionBuilder]

  import play.api.mvc.Handler
  import play.api.routing.sird.*

  object DefaultHandler extends Handler
  object V1Handler      extends Handler
  object V2Handler      extends Handler
  object V3Handler      extends Handler

  private val defaultRouter = Router.from { case GET(p"") =>
    DefaultHandler
  }

  private val v2Router = Router.from { case GET(p"/v2") =>
    V2Handler
  }

  private val routingMap = new VersionRoutingMap {
    override val defaultRouter: Router     = test.defaultRouter
    override val map: Map[Version, Router] = Map(Version2 -> v2Router)
  }

  class Test(implicit acceptHeader: Option[String]) {
    private val httpConfiguration: HttpConfiguration = HttpConfiguration("context")
    private val filters: HttpFilters                 = mock[HttpFilters]

    protected val errorHandler: HttpErrorHandler = mock[HttpErrorHandler]
    protected val correlationId: String          = "test-correlation-id"

    (() => filters.filters).stubs().returns(Seq.empty)

    MockIdGenerator.generateCorrelationId.returns(correlationId).anyNumberOfTimes()

    protected val routingMap: VersionRoutingMap = test.routingMap

    protected lazy val requestHandler: VersionRoutingRequestHandler =
      new VersionRoutingRequestHandler(routingMap, errorHandler, httpConfiguration, mockAppConfig, filters, actionBuilder, mockIdGenerator)

    def buildRequest(path: String): RequestHeader =
      acceptHeader
        .foldLeft(FakeRequest("GET", path)) { (req, accept) =>
          req.withHeaders((ACCEPT, accept))
        }

  }

  "Routing requests with no version" should {
    implicit val acceptHeader: None.type = None

    handleWithDefaultRoutes()
  }

  "Routing requests with valid version" should {
    implicit val acceptHeader: Some[String] = Some("application/vnd.hmrc.2.0+json")

    handleWithDefaultRoutes()
  }

  "Routing requests with v2" should {
    implicit val acceptHeader: Some[String] = Some("application/vnd.hmrc.2.0+json")

    handleWithVersionRoutes("/v2", V2Handler, Version2)
  }

  private def handleWithDefaultRoutes()(implicit acceptHeader: Option[String]): Unit = {
    "if the request ends with a trailing slash" when {
      "handler found" should {
        "use it" in new Test {
          MockedAppConfig.endpointsEnabled(Version2).returns(true).anyNumberOfTimes()

          requestHandler.routeRequest(buildRequest("/")) shouldBe Some(DefaultHandler)
        }
      }

      "handler not found" should {
        "try without the trailing slash" in new Test {
          MockedAppConfig.endpointsEnabled(Version2).returns(true).anyNumberOfTimes()

          requestHandler.routeRequest(buildRequest("")) shouldBe Some(DefaultHandler)
        }
      }
    }
  }

  private def handleWithVersionRoutes(path: String, handler: Handler, version: Version)(implicit acceptHeader: Option[String]): Unit = {
    "if the request ends with a trailing slash" when {
      "handler found" should {
        "use it" in new Test {
          MockedAppConfig.endpointsEnabled(version).returns(true).anyNumberOfTimes()

          requestHandler.routeRequest(buildRequest(s"$path/")) shouldBe Some(handler)
        }
      }

      "handler not found" should {
        "try without the trailing slash" in new Test {
          MockedAppConfig.endpointsEnabled(version).returns(true).anyNumberOfTimes()

          requestHandler.routeRequest(buildRequest(s"$path")) shouldBe Some(handler)
        }
      }
    }
  }

  "Routing requests to non default router with no version" should {
    implicit val acceptHeader: None.type = None

    "return 406" in new Test {

      val request: RequestHeader = buildRequest("/v1")
      inside(requestHandler.routeRequest(request)) { case Some(action: EssentialAction) =>
        val result = action.apply(request)

        status(result) shouldBe NOT_ACCEPTABLE
        header("X-CorrelationId", result) shouldBe Some(correlationId)
        contentAsJson(result) shouldBe Json.toJson(InvalidAcceptHeaderError)
      }
    }
  }

  "Routing requests with unsupported version" should {
    implicit val acceptHeader: Some[String] = Some("application/vnd.hmrc.5.0+json")

    "return 404" in new Test {

      private val request = buildRequest("/v1")

      inside(requestHandler.handlerForRequest(request)) { case (updatedRequest: RequestHeader, ea: EssentialAction) =>
        updatedRequest.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)

        val result: Accumulator[ByteString, Result] = ea.apply(request)

        status(result) shouldBe NOT_FOUND
        contentAsJson(result) shouldBe Json.toJson(UnsupportedVersionError)
      }
    }
  }

  "Routing requests for supported version but not enabled" when {
    implicit val acceptHeader: Some[String] = Some("application/vnd.hmrc.3.0+json")

    "the version has a route for the resource" must {
      "return 404 Not Found" in new Test {

        private val request = buildRequest("/v1")
        inside(requestHandler.routeRequest(request)) { case Some(action: EssentialAction) =>
          val result = action.apply(request)

          status(result) shouldBe NOT_FOUND
          contentAsJson(result) shouldBe Json.toJson(UnsupportedVersionError)

        }
      }
    }
  }

  "Attaching correlation ID to the request attribute" should {
    implicit val acceptHeader: Some[String] = Some("application/vnd.hmrc.2.0+json")

    "attach the generated correlation ID to the returned RequestHeader and pass it to routing" in new Test {
      private val capturingRouter = Router.from { case req @ GET(p"/v2") =>
        req.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)
        V1Handler
      }

      override protected val routingMap: VersionRoutingMap = new VersionRoutingMap {
        override val defaultRouter: Router     = test.defaultRouter
        override val map: Map[Version, Router] = Map(Version2 -> capturingRouter)
      }

      MockedAppConfig.endpointsEnabled(Version2).returns(true).anyNumberOfTimes()

      val (updatedRequest, handler): (RequestHeader, Handler) = requestHandler.handlerForRequest(buildRequest("/v2"))

      updatedRequest.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)
      handler shouldBe V1Handler
    }

    "pass the request with CorrelationIdKey attached to the errorHandler when route is not found" in new Test {
      MockedAppConfig.endpointsEnabled(Version2).returns(true).anyNumberOfTimes()

      (errorHandler.onClientError: (RequestHeader, Int, String) => Future[Result])
        .expects(*, *, *)
        .onCall { (req: RequestHeader, statusCode: Int, _: String) =>
          statusCode shouldBe NOT_FOUND
          req.attrs.get(CorrelationIdKey) shouldBe Some(correlationId)
          Future.successful(Results.NotFound)
        }

      inside(requestHandler.handlerForRequest(buildRequest("/v2/unknown"))) { case (updatedRequest: RequestHeader, ea: EssentialAction) =>
        val result: Accumulator[ByteString, Result] = ea.apply(updatedRequest)
        status(result) shouldBe NOT_FOUND
      }
    }
  }

}
